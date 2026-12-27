/**
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.devives.commons.manager;

import com.devives.commons.lang.ExceptionUtils;
import com.devives.commons.lang.call.Try;
import com.devives.commons.lang.function.FailableFunction1;
import com.devives.commons.lang.function.FailableSupplier;
import com.devives.commons.lang.ref.Ref;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.devives.commons.manager.Manager.*;

/**
 * Abstract implementation of a manager of objects with a lifecycle: creation, start, stop, destruction.
 * <p>
 * A key's lifecycle runs under a per-key lock from the {@link LockSource}: the initialization phases
 * ({@link #doInitializeEntry}, invoked from {@link #doComputeIfAbsent} and {@link #doReplace}) and the
 * deinitialization phases ({@link #doDeinitializeEntry}) run under the key's write lock, obtaining a
 * reference runs under its read lock. Thread-safety is defined by the chosen lock source (the
 * single-argument constructor uses the noop one). The order of the deinitialization phases, their
 * errors, and the only removal-cancelling situation ({@link StopRefusedException} at the stop phase)
 * are documented at {@link #doDeinitializeEntry}.
 * <p>
 * Extension points: {@link ManagedAdapter} — the start/stop/destroy phases of an object, {@link Hooks} —
 * object lifecycle events, {@code onEntryGot}/{@code onEntryAdded}/{@code onEntryRemoving}/{@code
 * onEntryRemoved} — record events.
 *
 * @param <K> type of key
 * @param <O> type of managed object
 * @author Vladimir Ivanov {@code <ivvlev@devives.com>}
 */
public abstract class AbstractManager<K, O> implements Manager<K, O> {

    private final Map<K, Entry<O>> entryMap_;
    private final LockSource<K> lockSource_;
    private final ManagedAdapter<O> defaultAdapter_;
    private final Hooks<K, O> hooks_;
    /**
     * Keys whose entry is in a lifecycle transition (initialization or de-initialization) currently
     * running on the calling thread.
     * <p>
     * Cross-thread access to a transitioning entry is already excluded by the per-key write lock, so this
     * per-thread registry guards the only remaining window: a reentrant operation on the same key from a
     * user callback (factory, adapter, hook or listener) running in the same thread under the same lock.
     * Such an operation would repeat an already running phase over captured references — double
     * stop/destroy, an orphaned second object, or an NPE over an entry cleared by the nested call — so it
     * is rejected with {@link ManagerException} instead.
     * <p>
     * Registration is done by the chokepoints of both transitions, {@link #doInitializeEntry(Object, Entry,
     * ObjectFactory, ManagedAdapter)} and {@link #doDeinitializeEntry(Object, Entry)}; the operation entry
     * points {@code doComputeIfAbsent}/{@code doReplace}/{@code doRemove} only check the set. Reentrant
     * reads ({@code get}/{@code getIfPresent}) are not gated. Write operations requested from the
     * {@link #onEntryGot(Entry)} notification are gated separately by {@link #entryGotCallbackDepth_}.
     */
    private final ThreadLocal<Set<K>> transitioningKeys_ = ThreadLocal.withInitial(HashSet::new);
    /**
     * Keys whose {@link #onEntryGot(Entry)} notification is currently running on the calling thread,
     * with nesting depth.
     * <p>
     * The notification runs while the calling thread already holds the key lock (a read lock on the
     * {@code get()}/{@code getIfPresent()} paths and on the entry-found branch of
     * {@code doComputeIfAbsent()}; a write lock on the entry-borrowed branch). A write operation on the
     * same key requested by user code inside the notification cannot pass the lock: under
     * {@code RWLockSource} a write-over-read request by the owning thread blocks forever
     * (self-deadlock, CM-09), while under reentrant or noop sources the same call would silently mutate
     * the entry underneath the ongoing read. The request is therefore rejected with
     * {@link ManagerException} uniformly, independently of the lock source.
     * <p>
     * A map with depth instead of a set: the notification can legitimately recurse via a reentrant
     * {@code get()}/{@code getIfPresent()} from the callback itself, and unregistering on return from the
     * nested notification must not open the gate while an outer notification of the same key is still
     * running. Reentrant reads are not gated.
     */
    private final ThreadLocal<Map<K, Integer>> entryGotCallbackDepth_ = ThreadLocal.withInitial(HashMap::new);
    /**
     * The cached values view. The field is intentionally non-volatile: done similarly to
     * {@code java.util.concurrent.ConcurrentHashMap#values()}, which caches its view fields
     * ({@code keySet}, {@code values}, {@code entrySet}) in plain transient fields as well.
     * <p>
     * This is a deliberate, analyzed trade-off ("benign data races", Java Concurrency in Practice, §16.3), not a defect.
     * <p>
     * Do not add {@code volatile} here.
     */
    private transient Collection<O> values_;
    /**
     * The cached keys view. The field is intentionally non-volatile: done similarly to
     * {@code java.util.concurrent.ConcurrentHashMap#keySet()} and {@code HashMap#keySet()}, which cache
     * their view fields in plain transient fields as well. The data race in the check-then-set idiom is
     * benign: {@code Collections.unmodifiableSet} over the live map key set view is an immutable, stateless
     * wrapper, so racing instances are behaviorally indistinguishable — the only observable outcome is
     * duplicate equivalent views, the losers are garbage-collected.
     * <p>
     * This is a deliberate, analyzed trade-off ("benign data races", Java Concurrency in Practice, §16.3), not a defect.
     * <p>
     * Do not add {@code volatile} here.
     */
    private transient Set<K> keySet_;

    /**
     * Creates a manager over the given entry map with a noop lock source, noop adapter and noop hooks.
     *
     * @param entryMap map holding the managed entries, must not be null
     */
    protected AbstractManager(Map<K, Entry<O>> entryMap) {
        this(entryMap,
                noopLockSource(),
                noopManagedAdapter(),
                noopHooks());
    }

    /**
     * Creates a manager with the full set of collaborators; every argument is required.
     *
     * @param entryMap       map holding the managed entries
     * @param lockSource     per-key lock source
     * @param defaultAdapter adapter used when an operation does not pass one explicitly
     * @param hooks          lifecycle hooks to notify
     */
    protected AbstractManager(Map<K, Entry<O>> entryMap,
                              LockSource<K> lockSource,
                              ManagedAdapter<O> defaultAdapter,
                              Hooks<K, O> hooks) {
        entryMap_ = Objects.requireNonNull(entryMap, "entryMap");
        lockSource_ = Objects.requireNonNull(lockSource, "entryLockSource");
        defaultAdapter_ = Objects.requireNonNull(defaultAdapter, "defaultAdapter");
        hooks_ = Objects.requireNonNull(hooks, "hooks");
    }

    @Override
    public boolean containsKey(K key) {
        Objects.requireNonNull(key);
        return doGetIfPresent(key, false) != null;
    }

    @Override
    public void forEach(BiConsumer<? super K, ? super O> action) {
        Objects.requireNonNull(action);
        // Источник ключей, переживающий мутацию карты во время итерации (CM-12): снимок для
        // небезопасных карт, слабосогласованное live-view для конкурентных (см. keysForIteration).
        keysForIteration().forEach((k) -> {
            O v = doGetIfPresent(k, false);
            if (v != null) {
                action.accept(k, v);
            }
        });
    }

    @Override
    public Set<K> keySet() {
        Set<K> ks = keySet_;
        if (ks == null) {
            ks = Collections.unmodifiableSet(entryMap_.keySet());
            keySet_ = ks;
        }
        return ks;
    }

    /**
     * Returns an unmodifiable collection view of the managed objects.
     *
     * @return unmodifiable collection of managed objects
     */
    public Collection<O> values() {
        Collection<O> vals = values_;
        if (vals == null) {
            vals = Collections.unmodifiableCollection(createValuesCollection(entryMap_::values));
            values_ = vals;
        }
        return vals;
    }

    /**
     * Creates the collection view of managed objects over the entries supplied by {@code valuesSupplier}.
     *
     * @param valuesSupplier supplier of the live collection of entries
     * @return collection view exposing the objects of the supplied entries
     */
    protected Collection<O> createValuesCollection(Supplier<Collection<Entry<O>>> valuesSupplier) {
        return new ValuesCollection<>(valuesSupplier);
    }

    /**
     * Read-only collection of the objects held by the entries of a live entry collection view.
     *
     * @param <O> type of managed object
     */
    protected static class ValuesCollection<O> extends AbstractCollection<O> {

        private final Supplier<Collection<Entry<O>>> valuesSupplier_;

        /**
         * Creates the view over the entries supplied by {@code valuesSupplier}.
         *
         * @param valuesSupplier supplier of the live collection of entries, must not be null
         */
        public ValuesCollection(Supplier<Collection<Entry<O>>> valuesSupplier) {
            valuesSupplier_ = Objects.requireNonNull(valuesSupplier);
        }

        /**
         * Returns the current live collection of entries.
         *
         * @return collection of entries backing this view
         */
        protected Collection<Entry<O>> values() {
            return valuesSupplier_.get();
        }

        @Override
        public Iterator<O> iterator() {
            return new ValuesIterator<>(values().iterator());
        }

        @Override
        public int size() {
            return values().size();
        }

        @Override
        public boolean contains(Object v) {
            if (v == null) {
                return false;
            }
            for (O value : this) {
                if (v.equals(value)) {
                    return true;
                }
            }
            return false;
        }

        private static class ValuesIterator<O> implements Iterator<O> {
            private final Iterator<Entry<O>> iterator_;

            public ValuesIterator(Iterator<Entry<O>> iterator) {
                iterator_ = Objects.requireNonNull(iterator);
            }

            public boolean hasNext() {
                return iterator_.hasNext();
            }

            public O next() {
                return iterator_.next().getObject();
            }
        }
    }


    @Override
    public O get(K key) throws ManagerException {
        try {
            Objects.requireNonNull(key);
            final O result = doGet(key);
            if (result == null) {
                throw new ManagerException(String.format("The manager does not contain an object with the key '%s'.", key), null);
            }
            return result;
        } catch (Exception e) {
            throw ExceptionUtils.asUnchecked(e);
        }
    }

    @Override
    public O getIfPresent(K key) {
        Objects.requireNonNull(key);
        return doGetIfPresent(key, true);
    }

    @Override
    public O computeIfAbsent(K key, Function<K, O> factory) {
        return computeIfAbsent(key, factory, getDefaultAdapter());
    }

    @Override
    public O computeIfAbsent(K key, ObjectFactory<O> factory) {
        return computeIfAbsent(key, factory, getDefaultAdapter());
    }

    @Override
    public O computeIfAbsent(K key, ManagedFactory<O> factory) {
        return computeIfAbsent(key, factory, factory);
    }

    @Override
    public O computeIfAbsent(K key, Function<K, O> factory, ManagedAdapter<O> adapter) {
        return computeIfAbsent(key, new KeyedObjectFactory<>(key, factory), adapter);
    }

    @Override
    public O computeIfAbsent(K key, ObjectFactory<O> factory, ManagedAdapter<O> adapter) {
        try {
            Objects.requireNonNull(key, "The key value is required.");
            Objects.requireNonNull(factory, "The factory value is required.");
            Objects.requireNonNull(adapter, "The adapter value is required.");
            return doComputeIfAbsent(key, factory, adapter);
        } catch (Exception e) {
            throw ExceptionUtils.asUnchecked(e);
        }
    }

    private static class KeyedObjectFactory<K, O> implements ObjectFactory<O> {

        private final K key;
        private final Function<K, O> factory;

        public KeyedObjectFactory(K key, Function<K, O> factory) {
            this.key = Objects.requireNonNull(key, "The key value is required.");
            this.factory = Objects.requireNonNull(factory, "The factory value is required.");
        }

        @Override
        public O createObject() throws Exception {
            return factory.apply(key);
        }
    }

    @Override
    public O put(K key, Function<K, O> factory) {
        return put(key, new KeyedObjectFactory<>(key, factory), getDefaultAdapter());
    }

    @Override
    public O put(K key, ObjectFactory<O> factory) {
        return put(key, factory, getDefaultAdapter());
    }

    @Override
    public O put(K key, ManagedFactory<O> factory) {
        return put(key, factory, factory);
    }

    @Override
    public O put(K key, ObjectFactory<O> factory, ManagedAdapter<O> adapter) {
        try {
            Objects.requireNonNull(key, "The key value is required.");
            Objects.requireNonNull(factory, "The factory value is required.");
            Objects.requireNonNull(adapter, "The adapter value is required.");
            return doReplace(key, factory, adapter);
        } catch (Exception e) {
            throw ExceptionUtils.asUnchecked(e);
        }
    }

    @Override
    public O remove(K key) {
        try {
            Objects.requireNonNull(key);
            return doRemove(key);
        } catch (Exception e) {
            throw ExceptionUtils.asUnchecked(e);
        }
    }

    @Override
    public List<O> removeAll() {
        return doRemoveAll();
    }

    @Override
    public void clear() {
        doClear();
    }

    @Override
    public boolean isEmpty() {
        return entryMap_.isEmpty();
    }

    @Override
    public int size() {
        return entryMap_.size();
    }

    /**
     * Returns the object for the key, re-reading the entry under the key's read lock and notifying
     * {@link #onEntryGot(Entry)} when the object is found.
     *
     * @param key entry key
     * @return the found object or {@code null}.
     */
    protected O doGet(K key) {
        try {
            return withKeyLock(key, entryLock -> withReadLock(entryLock, () -> {
                O result = null;
                final Entry<O> entry = internalGetEntryIfPresent(key);
                if (entry != null) {
                    result = entry.getObject();
                    if (result != null) {
                        notifyEntryGot(key, entry);
                    }
                }
                return result;
            }));
        } catch (Exception e) {
            throw ExceptionUtils.asUnchecked(e);
        }
    }

    /**
     * Returns the object for the key, having optimistically captured the entry before locking
     * (CM-20): a snapshot, not a presence guarantee.
     *
     * @param key    entry key
     * @param notify whether the internal {@link #onEntryGot(Entry)} notification must be invoked.
     * @return the found object or {@code null}.
     */
    protected O doGetIfPresent(K key, boolean notify) {
        O result = null;
        // Optimistically get entry without lock.
        final Entry<O> entry = internalGetEntryIfPresent(key);
        if (entry != null) {
            try {
                result = withKeyLock(key, entryLock -> withReadLock(entryLock, () -> {
                    // If object non set, it's equals entry not present.
                    final O object = entry.getObject();
                    if (notify && object != null) {
                        notifyEntryGot(key, entry);
                    }
                    return object;
                }));
            } catch (Exception e) {
                throw ExceptionUtils.asUnchecked(e);
            }
        }
        return result;
    }

    /**
     * Returns the object associated with the key, creating and initializing it via {@code factory} and
     * {@code adapter} when the key is absent. The found branch reads under the key read lock and notifies
     * {@link #onEntryGot(Entry)}; the creation branch upgrades to the write lock and runs
     * {@link #doInitializeEntry(Object, Entry, ObjectFactory, ManagedAdapter)}.
     *
     * @param key     entry key
     * @param factory object factory used when the key is absent
     * @param adapter managed object adapter for a newly created object
     * @return the existing or newly created object
     * @throws Exception              if creation or initialization fails
     * @throws ManagerException       if the key is transitioning on the current thread or its
     *                                {@link #onEntryGot(Entry)} notification is running
     */
    protected final O doComputeIfAbsent(final K key, final ObjectFactory<O> factory, final ManagedAdapter<O> adapter) throws Exception {
        assertKeyNotTransitioning(key);
        assertKeyNotInEntryGotCallback(key);
        return withKeyLock(key, entryLock -> withReadLock(entryLock, () -> {
            Entry<O> entry = internalGetEntryIfPresent(key);
            if (entry != null) {
                notifyEntryGot(key, entry);
                return entry.getObjectAndAdapter().object;
            }
            return withUpgradedLock(entryLock, () -> {
                Entry<O> upgradedEntry = Optional.ofNullable(internalGetEntryIfPresent(key)).orElseGet(this::doCreateEntry);
                assert upgradedEntry != null;
                if (upgradedEntry.getObjectAndAdapter() == null) {
                    doInitializeEntry(key, upgradedEntry, factory, adapter);
                } else {
                    notifyEntryGot(key, upgradedEntry);
                }
                return upgradedEntry.getObjectAndAdapter().object;
            });
        }));
    }

    private ManagedAdapter<O> getDefaultAdapter() {
        return Objects.requireNonNull(defaultAdapter_, "The default managed adapter not set. It's must be passed in to manager constructor.");
    }

    /**
     * Returns the lifecycle hooks this manager notifies.
     *
     * @return the hooks passed to the constructor
     */
    protected Hooks<K, O> getHooks() {
        return hooks_;
    }

    /**
     * Returns the entry mapped to the key in the internal entries map, without locking.
     *
     * @param k the key whose associated value is to be returned
     * @return the value to which the specified key is mapped, or
     * {@code null} if this map contains no mapping for the key
     * @throws NullPointerException if the specified key is null
     * @see ConcurrentHashMap#get(Object)
     */
    protected final Entry<O> internalGetEntryIfPresent(final K k) {
        return entryMap_.get(k);
    }

    /**
     * Associates the entry with the key in the internal entries map, without locking.
     *
     * @param k     key with which the specified value is to be associated
     * @param entry value to be associated with the specified key
     * @throws NullPointerException if the specified key or value is null
     *                              and this map does not permit null keys or values
     * @see ConcurrentHashMap#put(Object, Object)
     */
    protected final void internalPutEntry(final K k, final Entry<O> entry) {
        entryMap_.put(k, entry);
    }

    /**
     * Removes the entry for the key from the internal entries map and clears its object-and-adapter
     * reference, without locking.
     *
     * @param k key whose mapping is to be removed from the map
     * @return the previous value associated with <code>key</code>, or
     * <code>null</code> if there was no mapping for <code>key</code>.
     * @throws NullPointerException if the specified key is null
     * @see ConcurrentHashMap#remove(Object)
     */
    protected final Entry<O> internalRemoveAndClearEntry(final K k) {
        Entry<O> entry = internalRemoveEntry(k);
        if (entry != null) {
            entry.clearObjectAndAdapter();
        }
        return entry;
    }

    /**
     * Removes the entry for the key from the internal entries map without clearing it, under the caller's
     * responsibility for the removed entry's lifecycle.
     *
     * @param k key whose mapping is to be removed from the map
     * @return the previous entry associated with {@code k}, or {@code null}.
     */
    protected final Entry<O> internalRemoveEntry(final K k) {
        return entryMap_.remove(k);
    }

    /**
     * Replaces the object associated with the key. The previous object, if present, is deinitialized:
     * stopped, removed from the manager and destroyed. The new object is created, started and published
     * under the key.
     * <p>
     * Similarly to {@link java.util.Map#put(Object, Object)}, the method returns the previous object.
     * The new object can be obtained by {@link #get(Object)} or {@link #getIfPresent(Object)}.
     * <p>
     * Replacement is not atomic: {@code doDeinitializeEntry} runs before {@code doInitializeEntry}.
     * If creation or startup of the new object fails, the previous object is <em>not</em> restored
     * and the {@code key} is removed from the manager; the failure is not rolled back.
     * <p>
     * If the previous object's closure is refused with {@link StopRefusedException}, the
     * replacement is cancelled: the refusal's cause propagates, the new object is not created and
     * the {@code key} keeps its previous, still-running object.
     *
     * @param key     entry key whose object is replaced
     * @param factory object factory for the new object
     * @param adapter managed object adapter for the new object
     * @return the previous instance of {@code O} if it was present, otherwise {@code null}.
     * @throws ManagerException if {@code key} is already in a lifecycle transition performed by the
     *                          current thread (reentrant replacement of a key being initialized or removed)
     *                          or its {@link #onEntryGot(Entry)} notification is running on the current
     *                          thread (reentrant write from the callback, see {@link #entryGotCallbackDepth_}).
     */
    protected final O doReplace(K key, ObjectFactory<O> factory, ManagedAdapter<O> adapter) throws Exception {
        assertKeyNotTransitioning(key);
        assertKeyNotInEntryGotCallback(key);
        return withKeyLock(key, entryLock -> withWriteLock(entryLock, () -> {
            O result = null;
            Entry<O> entry = internalGetEntryIfPresent(key);
            if (entry != null) {
                ObjectAndAdapter<O> objectAndAdapter = entry.getObjectAndAdapter();
                if (objectAndAdapter != null) {
                    result = objectAndAdapter.object;
                    doDeinitializeEntry(key, entry);
                }
            }
            entry = Optional.ofNullable(entry).orElseGet(this::doCreateEntry);
            doInitializeEntry(key, entry, factory, adapter);
            return result;
        }));
    }

    /**
     * Creates an object, binds it to the entry, publishes the entry in the manager map,
     * starts the object, and notifies entry lifecycle callbacks.
     * If any step fails, performs rollback of the already completed initialization stages.
     *
     * @param key     entry key
     * @param entry   entry to initialize
     * @param factory object factory
     * @param adapter managed object adapter
     * @throws Exception if creation or any subsequent initialization stage fails
     */
    protected final void doInitializeEntry(K key, Entry<O> entry, ObjectFactory<O> factory, ManagedAdapter<O> adapter) throws Exception {
        beginKeyTransition(key);
        try {
            final O object = doObjectCreate(factory, adapter, key);
            Try.runnable(() -> {
                entry.initObjectAndAdapter(object, adapter);
                // Помещаю Entry в карту до вызова #doStartObject(), что бы текущий поток, при
                // рекурсивном вызове текущего метода, мог получить ссылку на этот Entry.
                internalPutEntry(key, entry);
                Try.runnable(() -> {
                    doStartObject(object, adapter);
                    Try.runnable(() -> {
                        notifyEntryAdded(key, entry);
                    }).onCatch((th) -> {
                        // Исключение остановки не должно подменять исходное исключение.
                        // Error не ловим: сбежав из обработчика, он становится primary по правилу
                        // merge TryRunnableScope (th присоединится через notLinked), CM-44.
                        try {
                            doStopObject(object, adapter, false);
                        } catch (Exception e) {
                            ExceptionUtils.addSuppressedUnlessSelf(th, e);
                        }
                        throw th;
                    }).run();
                }).onCatch((th) -> {
                    internalRemoveAndClearEntry(key);
                    throw th;
                }).run();
            }).onCatch((th) -> {
                internalDestroyObject(object, adapter);
                throw th;
            }).run();
        } finally {
            endKeyTransition(key);
        }
    }

    /**
     * Deinitializes the object bound to the entry. The phases run in this order: stop,
     * {@link #onEntryRemoving(Object, Entry)} notification (informational), removal and clearing
     * of the entry, destroy, {@link #onEntryRemoved(Object, Entry)} notification — destroy runs
     * after the entry has left the manager (CM-17).
     * <p>
     * This method is the only place where a removal can be cancelled: when the stop phase throws
     * {@link StopRefusedException} (a refusal by {@link ManagedAdapter#stopObject(Object)} or
     * {@link Manager.Hooks#onObjectStopping(Object)}), the remaining phases do not run — the entry
     * stays in the manager with its object, and the original cause of the refusal is rethrown.
     * <p>
     * Any other failure (a stop error, a throwing notification, a removal or destroy error) does
     * not interrupt the pipeline: every phase runs, and the collected errors are thrown to the
     * caller together (CM-21).
     *
     * @param key   entry key
     * @param entry entry whose object is deinitialized
     * @throws Exception if the stop was refused — the removal is cancelled and the refusal's
     *                   original cause is rethrown; otherwise if any phase failed, with the phase
     *                   errors collected and thrown together
     */
    protected final void doDeinitializeEntry(K key, Entry<O> entry) throws Exception {
        beginKeyTransition(key);
        try {
            final ObjectAndAdapter<O> objectAndAdapter = entry.getObjectAndAdapter();
            final Ref<Throwable> stopFailureRef = Ref.ofNullable(null);
            try {
                doStopObject(objectAndAdapter.object, objectAndAdapter.adapter, true);
            } catch (StopRefusedException e) {
                throw ExceptionUtils.asUnchecked(StopRefusedException.unwrapCause(e));
            } catch (Throwable th) {
                stopFailureRef.set(th);
            }
            ExceptionUtils.collectAndThrow(
                    () -> stopFailureRef.ifPresent(throwable -> {
                        throw ExceptionUtils.asUnchecked(throwable);
                    }),
                    () -> notifyEntryRemoving(key, entry),
                    () -> internalRemoveAndClearEntry(key),
                    () -> internalDestroyObject(objectAndAdapter.object, objectAndAdapter.adapter),
                    () -> notifyEntryRemoved(key, entry)
            );
        } finally {
            endKeyTransition(key);
        }
    }

    /**
     * Creates a new entry via {@link #newEntry()} and requires the result to be non-null.
     *
     * @param <E> concrete entry type
     * @return the newly created entry
     */
    protected final <E extends Entry<O>> E doCreateEntry() {
        return Objects.requireNonNull(newEntry(), String.format("The `%s#newEntry()` method did not return an instance.", getClass().getCanonicalName()));
    }

    /**
     * Creates a new empty entry; override to provide a custom {@link Entry} implementation.
     *
     * @param <E> concrete entry type
     * @return the newly created entry
     */
    @SuppressWarnings("unchecked")
    protected <E extends Entry<O>> E newEntry() {
        return (E) new Entry<O>();
    }

    /**
     * Deinitializes the object bound to the entry via {@link #doDeinitializeEntry(Object, Entry)}
     * and returns it. Returns {@code null} without deinitializing when the entry has no bound
     * object (e.g. it was deinitialized concurrently — CM-19).
     * <p>
     * The method is called after a write lock is set.
     *
     * @param key   key
     * @param entry object entry
     * @return the removed object or {@code null}.
     * @throws Exception if the deinitialization failed (see {@link #doDeinitializeEntry(Object, Entry)}).
     */
    protected final O doRemoveEntry(K key, Entry<O> entry) throws Exception {
        O result = null;
        final ObjectAndAdapter<O> objectAndAdapter = entry.getObjectAndAdapter();
        if (objectAndAdapter != null) {
            doDeinitializeEntry(key, entry);
            result = objectAndAdapter.object;
        }
        return result;
    }

    /**
     * Removes the entry for the key under the key write lock, deinitializing its object via
     * {@link #doRemoveEntry(Object, Entry)}.
     *
     * @param key entry key
     * @return the removed object or {@code null} if the key is absent.
     * @throws Exception              if the object stop/destroy phases fail
     * @throws ManagerException       if the key is transitioning on the current thread or its
     *                                {@link #onEntryGot(Entry)} notification is running
     */
    protected O doRemove(K key) throws Exception {
        assertKeyNotTransitioning(key);
        assertKeyNotInEntryGotCallback(key);
        O result = null;
        Entry<O> entry = internalGetEntryIfPresent(key);
        if (entry != null) {
            result = withKeyLock(key, entryLock -> withWriteLock(entryLock, () -> {
                final Entry<O> currentEntry = internalGetEntryIfPresent(key);
                return currentEntry != null ? doRemoveEntry(key, currentEntry) : null;
            }));
        }
        return result;
    }

    /**
     * Removes every entry through the {@link #doRemoveKeys(Iterable, Consumer)} protocol, collecting the
     * removed objects.
     *
     * @return list of the removed objects.
     */
    protected List<O> doRemoveAll() {
        final List<O> removedItemList = new ArrayList<>();
        doRemoveKeys(keysForIteration(), removedItemList::add);
        return removedItemList;
    }

    /**
     * Removes every entry through the {@link #doRemoveKeys(Iterable, Consumer)} protocol without
     * collecting the removed objects.
     */
    protected void doClear() {
        doRemoveKeys(keysForIteration(), null);
    }

    /**
     * Source of keys for traversals that must survive structural map changes during iteration: the
     * bulk removal {@link #doRemoveAll()}/{@link #doClear()} and {@link #forEach(BiConsumer)} (whose
     * action may modify the manager).
     * <p>
     * Implementations over non-concurrent maps (e.g. {@code HashMap}) must return a snapshot of the
     * keys: traversing a live view while the map is modified throws
     * {@code ConcurrentModificationException}. Thread-safe implementations may return a
     * weakly-consistent live view — callers must not rely on whether keys added during the traversal
     * are visible or not.
     *
     * @return keys for a traversal that survives a map mutation during iteration.
     */
    protected abstract Iterable<K> keysForIteration();

    /**
     * Bulk removal protocol: removes each key via {@link #doRemove(Object)}, continuing on errors.
     * <p>
     * A {@link VirtualMachineError} aborts the operation immediately. Any other error is collected
     * into {@code ManagerException("Error while removing key: '<key>'")}; a single collected error is
     * rethrown as-is, several are aggregated into
     * {@code ManagerException("Errors occurred while removing keys: [...]")} with the per-key errors
     * attached as suppressed. Keys that failed in the stop/destroy phases are still taken off the map
     * in the deinitialization finally block (CM-21), so a throw leaves no such keys behind; only a key
     * whose removal the adapter cancelled with {@link StopRefusedException} remains.
     *
     * @param keys        keys to remove; a live view is allowed (see {@link #keysForIteration()}).
     * @param removedSink sink for the removed objects or {@code null}. The sink is required only
     *                    where the list of removed objects is part of the contract
     *                    ({@link #doRemoveAll()}); {@link #doClear()} passes {@code null}: retaining
     *                    references to every destroyed object until the operation ends is an
     *                    unprofiled memory burden on large managers.
     */
    private void doRemoveKeys(Iterable<K> keys, Consumer<O> removedSink) {
        final List<ManagerException> exceptionList = new ArrayList<>();
        final List<K> failedKeyList = new ArrayList<>();
        for (K key : keys) {
            try {
                // The write lock will set in doRemove().
                final O item = doRemove(key);
                if (item != null && removedSink != null) {
                    removedSink.accept(item);
                }
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable e) {
                failedKeyList.add(key);
                exceptionList.add(new ManagerException("Error while removing key: '" + key + "'", e));
            }
        }
        if (exceptionList.size() == 1) {
            throw ExceptionUtils.asUnchecked(exceptionList.stream().findFirst().get());
        } else if (exceptionList.size() > 1) {
            ManagerException me = new ManagerException(String.format("Errors occurred while removing keys: %s", failedKeyList));
            exceptionList.forEach(me::addSuppressed);
            throw ExceptionUtils.asUnchecked(me);
        }
    }

    /**
     * Acquires the lock for the key via {@link LockSource#acquire(Object)}.
     *
     * @param key key
     * @return the lock for the key
     */
    protected final Lock acquireLock(K key) {
        return lockSource_.acquire(key);
    }

    /**
     * Releases the lock for the key via {@link LockSource#release(Object)}.
     *
     * @param key key
     */
    protected final void releaseLock(K key) {
        lockSource_.release(key);
    }

    /**
     * Owner of the per-key locking protocol (CM-15): acquires the key lock via
     * {@link #acquireLock(Object)} and guarantees exactly one {@link #releaseLock(Object)} whatever
     * the outcome of {@code action}. The "every acquire has a release" invariant lives here and
     * nowhere else: the manager methods do not reimplement the protocol, they call
     * {@link #withReadLock(Lock, FailableSupplier)}, {@link #withWriteLock(Lock, FailableSupplier)}
     * and {@link #withUpgradedLock(Lock, FailableSupplier)} inside {@code action}.
     *
     * @param <R>    result type of the operation
     * @param key    key
     * @param action operation body receiving the key lock
     * @return the result of {@code action}
     * @throws Exception if {@code action} (or the lock source) throws — release runs in finally
     */
    protected final <R> R withKeyLock(K key, FailableFunction1<Lock, R> action) throws Exception {
        final Lock entryLock = acquireLock(key);
        try {
            return action.apply(entryLock);
        } finally {
            releaseLock(key);
        }
    }

    /**
     * Owner of the lockRead/unlockRead pair: unlock strictly in finally. Runs {@code action} under the
     * entry's read lock.
     *
     * @param <R>       result type of {@code action}
     * @param entryLock entry (key) lock
     * @param action    read-section body
     * @return the result of {@code action}
     * @throws Exception if {@code action} throws — unlockRead runs in finally
     */
    protected final <R> R withReadLock(Lock entryLock, FailableSupplier<R> action) throws Exception {
        entryLock.lockRead();
        try {
            return action.get();
        } finally {
            entryLock.unlockRead();
        }
    }

    /**
     * Owner of the lockWrite/unlockWrite pair: unlock strictly in finally. Runs {@code action} under the
     * entry's write lock.
     *
     * @param <R>       result type of {@code action}
     * @param entryLock entry (key) lock
     * @param action    write-section body
     * @return the result of {@code action}
     * @throws Exception if {@code action} throws — unlockWrite runs in finally
     */
    protected final <R> R withWriteLock(Lock entryLock, FailableSupplier<R> action) throws Exception {
        entryLock.lockWrite();
        try {
            return action.get();
        } finally {
            entryLock.unlockWrite();
        }
    }

    /**
     * Owner of the upgradeLock/downgradeLock pair: downgrade strictly in finally, right after the
     * section.
     * <p>
     * {@link Lock#upgradeLock()} is called outside the {@code try}: if it throws, {@code downgradeLock()}
     * is not called — by the {@link Lock#upgradeLock()} contract the implementation must itself restore
     * the read acquisition that the outer {@link #withReadLock(Lock, FailableSupplier)} will balance
     * with its single {@code unlockRead()}.
     *
     * @param <R>       result type of {@code action}
     * @param entryLock entry (key) lock whose read lock the calling thread already holds
     * @param action    section body to run under the upgraded lock
     * @return the result of {@code action}
     * @throws Exception if {@code action} throws — downgradeLock runs in finally
     */
    protected final <R> R withUpgradedLock(Lock entryLock, FailableSupplier<R> action) throws Exception {
        entryLock.upgradeLock();
        try {
            return action.get();
        } finally {
            entryLock.downgradeLock();
        }
    }

    /**
     * Marks the key as transitioning on the current thread for the scope of a lifecycle transition.
     *
     * @param key entry key
     * @throws ManagerException if the key is already transitioning on the current thread, i.e. the call is
     *                          a reentrant entry into a transition (see {@link #transitioningKeys_})
     */
    private void beginKeyTransition(K key) throws ManagerException {
        if (!transitioningKeys_.get().add(key)) {
            throw transitioningKeyError(key);
        }
    }

    private void endKeyTransition(K key) {
        final Set<K> keys = transitioningKeys_.get();
        keys.remove(key);
        if (keys.isEmpty()) {
            // Do not retain an empty set on pooled threads after the last transition of the scope.
            transitioningKeys_.remove();
        }
    }

    private void assertKeyNotTransitioning(K key) throws ManagerException {
        if (transitioningKeys_.get().contains(key)) {
            throw transitioningKeyError(key);
        }
    }

    private ManagerException transitioningKeyError(K key) {
        return new ManagerException(String.format(
                "The key '%s' is in a lifecycle transition performed by the current operation."
                        + " Reentrant modification of the same key from a factory, adapter, hook or listener is forbidden."
                        + " Throw an exception to cancel the ongoing operation; use get()/getIfPresent() for reentrant read access.",
                key));
    }

    /**
     * Notifies that the managed object has been obtained, guarding reentrant write operations on the
     * same key from the callback (see {@link #entryGotCallbackDepth_}).
     *
     * @param key   entry key
     * @param entry the record
     */
    protected final void notifyEntryGot(final K key, final Entry<O> entry) {
        beginEntryGotCallback(key);
        try {
            onEntryGot(entry);
        } finally {
            endEntryGotCallback(key);
        }
    }

    private void beginEntryGotCallback(K key) {
        entryGotCallbackDepth_.get().merge(key, 1, Integer::sum);
    }

    private void endEntryGotCallback(K key) {
        final Map<K, Integer> depths = entryGotCallbackDepth_.get();
        depths.compute(key, (k, depth) -> depth != null && depth > 1 ? depth - 1 : null);
        if (depths.isEmpty()) {
            // Do not retain an empty map on pooled threads after the last notification of the scope.
            entryGotCallbackDepth_.remove();
        }
    }

    /**
     * Rejects a write operation on a key whose {@link #onEntryGot(Entry)} notification is running on the
     * calling thread: the thread already holds the key lock, so the write could not acquire it.
     *
     * @param key entry key
     * @throws ManagerException if the notification for the key is running on the current thread
     */
    protected final void assertKeyNotInEntryGotCallback(final K key) throws ManagerException {
        if (entryGotCallbackDepth_.get().containsKey(key)) {
            throw entryGotCallbackKeyError(key);
        }
    }

    private ManagerException entryGotCallbackKeyError(K key) {
        return new ManagerException(String.format(
                "The entry-got notification for key '%s' is running on the current operation."
                        + " Write operations (computeIfAbsent/put/remove) on the same key from a hook or listener are forbidden:"
                        + " the key lock is already held by this thread and a write request would deadlock."
                        + " Throw an exception to cancel the ongoing operation; use get()/getIfPresent() for reentrant read access.",
                key));
    }

    /**
     * This method is called after a reference to the managed object has been successfully obtained.
     * <p>
     * At the time of invocation, a read lock is set for the record.
     * <p>
     * Write operations on the same key ({@code computeIfAbsent()}/{@code put()}/{@code remove()}) requested
     * from this notification are rejected with {@link ManagerException}: this thread already holds the key
     * lock, so a write request would deadlock under {@code RWLockSource} (CM-09). Reentrant
     * {@code get()}/{@code getIfPresent()} and operations on other keys are allowed.
     *
     * @param entry the record
     */
    protected void onEntryGot(Entry<O> entry) {

    }

    /**
     * Notifies that the entry has been added by invoking {@link #onEntryAdded(Entry)}.
     *
     * @param key   entry key
     * @param entry the record
     */
    protected final void notifyEntryAdded(K key, Entry<O> entry) {
        onEntryAdded(entry);
    }

    /**
     * This method is called after a record has been successfully created and the managed object has been started.
     * <p>
     * At the time of invocation, a write lock is set for the record. The current thread will be able to obtain a valid object
     * by calling {@link #get(Object)} or {@link #getIfPresent(Object)}. Other threads will wait for the lock to be released.
     * <p>
     * An exception thrown from this method rolls back the newly added record, stops and destroys the managed object,
     * and then aborts the current action.
     * <p>
     * This is a record-registration failure, not a failure of an object lifecycle phase:
     * {@link Manager.Hooks#onObjectFailure(Object, Throwable)} reports failures of the start/stop phases only
     * and is not notified for this exception (CM-16). The exception propagates to the caller of the public
     * operation; a failure of the rollback stop itself is notified via {@code onObjectFailure} as usual.
     *
     * @param entry the record
     */
    protected void onEntryAdded(Entry<O> entry) {

    }

    /**
     * Notifies that the record is being removed by invoking {@link #onEntryRemoving(Object, Entry)}.
     *
     * @param key   entry key
     * @param entry the record
     */
    protected final void notifyEntryRemoving(K key, Entry<O> entry) {
        onEntryRemoving(key, entry);
    }

    /**
     * This method is called after the managed object's stop phase and before the record is removed
     * from the manager. The callback also runs when the stop phase failed: a stop error does not
     * cancel the removal or the destruction, and is thrown to the caller together with the errors
     * of the other deinitialization phases.
     * <p>
     * At the time of invocation, a write lock is set for the record.
     * <p>
     * The callback is informational: an exception thrown from this method is collected and thrown
     * the same way — it cannot cancel the removal. The only way to cancel a removal is a
     * {@link StopRefusedException} thrown by the stop phase preceding this callback
     * ({@link ManagedAdapter#stopObject(Object)} or {@link Manager.Hooks#onObjectStopping(Object)});
     * see {@link #doDeinitializeEntry(Object, Entry)}.
     *
     * @param key   entry key
     * @param entry the record
     */
    protected void onEntryRemoving(K key, Entry<O> entry) {
        onEntryRemoving(entry);
    }

    /**
     * Legacy signature of {@link #onEntryRemoving(Object, Entry)}: invoked by its default
     * implementation, so existing overrides keep working. The callback contract is defined in
     * {@link #onEntryRemoving(Object, Entry)}.
     *
     * @param entry the record
     * @deprecated 0.10.2 Use {@link #onEntryRemoving(Object, Entry)}.
     */
    @Deprecated
    protected void onEntryRemoving(Entry<O> entry) {

    }

    /**
     * Notifies that the record has been removed by invoking {@link #onEntryRemoved(Object, Entry)}.
     *
     * @param key   entry key
     * @param entry the record
     */
    protected final void notifyEntryRemoved(K key, Entry<O> entry) {
        onEntryRemoved(key, entry);
    }

    /**
     * This method is called at the end of the deinitialization: the record has already been removed
     * from the manager and cleared, and the managed object has been destroyed — after the full
     * release of the resources associated with it. The callback also runs when the preceding phases
     * failed.
     * <p>
     * At the time of invocation, a write lock is set for the record; {@link Entry#getObject()}
     * already returns {@code null}.
     * <p>
     * The callback is informational: an exception thrown from this method does not undo the
     * removal; it is collected and thrown to the caller together with the errors of the other
     * deinitialization phases (see {@link #doDeinitializeEntry(Object, Entry)}).
     *
     * @param key   entry key
     * @param entry the record
     */
    protected void onEntryRemoved(K key, Entry<O> entry) {
        onEntryRemoved(entry);
    }

    /**
     * Legacy signature of {@link #onEntryRemoved(Object, Entry)}: invoked by its default
     * implementation, so existing overrides keep working. The callback contract is defined in
     * {@link #onEntryRemoved(Object, Entry)}.
     *
     * @param entry the record
     * @deprecated 0.10.2 Use {@link #onEntryRemoved(Object, Entry)}.
     */
    @Deprecated
    protected void onEntryRemoved(Entry<O> entry) {

    }

    /**
     * Creates the object via {@code factory}, requires a non-null result, and notifies
     * {@link Hooks#onObjectCreated(Object, Object)}. If the notification fails, the object is destroyed
     * and the failure is rethrown.
     *
     * @param factory object factory
     * @param adapter adapter used to destroy the object if the created-notification fails
     * @param key     entry key, reported to the notification and the null-result error message
     * @return the created object
     * @throws Exception if the factory returns null or fails, or {@code onObjectCreated} throws
     */
    protected final O doObjectCreate(ObjectFactory<O> factory, ManagedAdapter<O> adapter, K key) throws Exception {
        final O object = Objects.requireNonNull(
                factory.createObject(),
                String.format("The object factory for key '%s' returned null.", key));
        Try.runnable(() -> {
            getHooks().onObjectCreated(key, object);
        }).onCatch((th) -> {
            internalDestroyObject(object, adapter);
            throw th;
        }).run();
        return object;
    }

    /**
     * Starts the object: notifies {@link Hooks#onObjectStarting(Object)}, runs
     * {@link ManagedAdapter#startObject(Object)}, notifies {@link Hooks#onObjectStarted(Object)}.
     * A failure of {@code onObjectStarted} stops the object first via a non-cancellable
     * {@link #doStopObject(Object, ManagedAdapter, boolean) stop}; the rollback stop failure is attached
     * to the start failure as suppressed so the original error reaches the caller. Any start-phase
     * failure is reported via {@link #internalFailObject(Object, ManagedAdapter, Throwable)} and
     * rethrown.
     *
     * @param object  the object to start
     * @param adapter the adapter performing the start
     * @throws Exception if the start phase fails
     */
    protected final void doStartObject(O object, ManagedAdapter<O> adapter) throws Exception {
        Try.runnable(() -> {
            getHooks().onObjectStarting(object);
            adapter.startObject(object);
            Try.runnable(() -> {
                getHooks().onObjectStarted(object);
            }).onCatch((th) -> {
                try {
                    doStopObject(object, adapter, false);
                } catch (Exception e) {
                    // Ошибка остановки не должна подменять исходную ошибку.
                    // Error не ловим: merge TryRunnableScope делает его primary, th — suppressed (CM-44).
                    ExceptionUtils.addSuppressedUnlessSelf(th, e);
                }
                throw th;
            }).run();
        }).onCatch((th) -> {
            internalFailObject(object, adapter, th);
            throw th;
        }).run();
    }

    /**
     * Notifies {@link Hooks#onObjectFailure(Object, Throwable)} about a failed start/stop phase.
     *
     * @param object    the object whose phase failed
     * @param adapter   the adapter the failed phase belonged to (not used; kept for symmetry)
     * @param throwable the failure cause
     * @throws Exception if the notification throws
     */
    protected final void internalFailObject(O object, ManagedAdapter<O> adapter, Throwable throwable) throws Exception {
        getHooks().onObjectFailure(object, throwable);
    }

    /**
     * Stops the object via {@link #internalStopObject(Object, ManagedAdapter)}; a failure is reported
     * via {@link #internalFailObject(Object, ManagedAdapter, Throwable)} and rethrown.
     * <p>
     * This is a {@code cancellable} stop: {@link StopRefusedException} is a controlled refusal,
     * not a failure — it is rethrown as-is, with the refusal itself reported via
     * {@link Hooks#onObjectFailure(Object, Throwable)}.
     *
     * @param object  the object to stop
     * @param adapter the adapter performing the stop
     * @throws StopRefusedException if the adapter refused to close the object
     * @throws Exception if the stop phase fails
     * @deprecated 0.10.0 Use {@link #doStopObject(Object, ManagedAdapter, boolean)}
     */
    @Deprecated
    protected final void doStopObject(O object, ManagedAdapter<O> adapter) throws Exception {
        doStopObject(object, adapter, true);
    }

    /**
     * Stops the object via {@link #internalStopObject(Object, ManagedAdapter)}; a failure is reported
     * via {@link #internalFailObject(Object, ManagedAdapter, Throwable)} and rethrown.
     * <p>
     * When {@code cancellable} is {@code true}, {@link StopRefusedException} is a controlled
     * refusal, not a failure: it is rethrown as-is, with the refusal itself reported via
     * {@link Hooks#onObjectFailure(Object, Throwable)}. When {@code false} — on rollback paths where
     * the enclosing operation cannot be cancelled — a refusal has nothing to cancel: it is unwrapped
     * to its cause (the wrapper's suppressed exceptions are attached to it) and handled as an
     * ordinary stop failure, reported via {@link Hooks#onObjectFailure(Object, Throwable)} and thrown.
     *
     * @param object      the object to stop
     * @param adapter     the adapter performing the stop
     * @param cancellable whether {@link StopRefusedException} may cancel the enclosing operation
     * @throws StopRefusedException if the adapter refused and {@code cancellable} is {@code true}
     * @throws Exception                   if the stop phase fails
     */
    protected final void doStopObject(O object, ManagedAdapter<O> adapter, boolean cancellable) throws Exception {
        Try.runnable(() -> {
            internalStopObject(object, adapter);
        }).onCatch((th) -> {
            if (th instanceof StopRefusedException) {
                if (!cancellable) {
                    // Не отменяемая остановка: разворачиваем в обычную ошибку.
                    th = StopRefusedException.unwrapCause((StopRefusedException) th);
                }
            }
            try {
                internalFailObject(object, adapter, th);
            } catch (Exception th2) {
                // Ошибка обработки ошибки не должна подменять исходную ошибку.
                ExceptionUtils.addSuppressedUnlessSelf(th, th2);
            }
            throw ExceptionUtils.asUnchecked(th);
        }).run();
    }

    /**
     * Runs the stop phase: notifies {@link Hooks#onObjectStopping(Object)}, stops the object via
     * {@link ManagedAdapter#stopObject(Object)}, notifies {@link Hooks#onObjectStopped(Object)}.
     * All steps run in one collecting scope, so failures are aggregated into a single thrown exception.
     * <p>
     * {@link StopRefusedException} takes priority over collected hook failures: it is thrown as the
     * primary exception with the collected failures attached as suppressed, and
     * {@link Hooks#onObjectStopped(Object)} is not called.
     *
     * @param object  the object to stop
     * @param adapter the adapter performing the stop
     * @throws StopRefusedException if the adapter refused to close the object
     * @throws Exception if any stop-phase step failed
     */
    protected final void internalStopObject(final O object, final ManagedAdapter<O> adapter) throws StopRefusedException, Exception {
        List<Throwable> errors = new ArrayList<>();
        try {
            getHooks().onObjectStopping(object);
        } catch (StopRefusedException ace) {
            throw ace;
        } catch (Throwable th) {
            errors.add(th);
        }
        try {
            // Любое исключение адаптера, включая StopRefusedException (контролируемый отказ),
            // будет направлено в internalFailObject/onObjectFailure во внешнем doStopObject();
            // cancellable определяет только форму: отказ as-is или развёрнутая причина.
            adapter.stopObject(object);
        } catch (Throwable th) {
            for (Throwable error : errors) {
                ExceptionUtils.addSuppressedUnlessSelf(th, error);
            }
            throw th;
        }
        try {
            getHooks().onObjectStopped(object);
        } catch (Throwable th) {
            errors.add(th);
        }
        ExceptionUtils.throwCollected(errors);
    }

    /**
     * Runs the destroy phase: notifies {@link Hooks#onObjectDestroying(Object)}, destroys the object via
     * {@link ManagedAdapter#destroyObject(Object)}, notifies {@link Hooks#onObjectDestroyed(Object)}.
     * All steps run in one collecting scope, so failures are aggregated into a single thrown exception.
     *
     * @param object  the object to destroy
     * @param adapter the adapter performing the destroy
     * @throws Exception if any destroy-phase step failed
     */
    protected final void internalDestroyObject(O object, ManagedAdapter<O> adapter) throws Exception {
        ExceptionUtils.collectAndThrow(
                () -> getHooks().onObjectDestroying(object),
                () -> adapter.destroyObject(object),
                () -> getHooks().onObjectDestroyed(object)
        );
    }

    /**
     * Immutable class for storing of the pair of objects.
     *
     * @param <O> type of managed object
     */
    protected final static class ObjectAndAdapter<O> {

        /**
         * The managed object.
         */
        public final O object;
        /**
         * The adapter managing the object's lifecycle.
         */
        public final ManagedAdapter<O> adapter;

        /**
         * Creates an immutable pair; both arguments are required.
         *
         * @param object  the managed object
         * @param adapter the object's lifecycle adapter
         */
        public ObjectAndAdapter(O object, ManagedAdapter<O> adapter) {
            this.object = Objects.requireNonNull(object);
            this.adapter = Objects.requireNonNull(adapter);
        }

    }

    /**
     * Map record holding a volatile reference to the object-and-adapter pair; the reference is {@code null}
     * while the entry is unbound (not yet initialized or already cleared on removal).
     *
     * @param <O> type of managed object
     */
    protected static class Entry<O> {
        /**
         * Volatile variable for the atomic non blocking read write operations.
         */
        private volatile ObjectAndAdapter<O> objectAndAdapter_ = null;

        /**
         * Creates an unbound entry.
         */
        public Entry() {
        }

        /**
         * Returns the managed object of the current pair, or {@code null} if the entry is unbound.
         *
         * @return the managed object or {@code null}.
         */
        public O getObject() {
            final ObjectAndAdapter<O> objectAndAdapter = objectAndAdapter_;
            return objectAndAdapter != null ? objectAndAdapter.object : null;
        }

        /**
         * Returns the current object-and-adapter pair, or {@code null} if the entry is unbound.
         *
         * @return the pair or {@code null}.
         */
        public ObjectAndAdapter<O> getObjectAndAdapter() {
            return objectAndAdapter_;
        }

        private ObjectAndAdapter<O> initObjectAndAdapter(O object, ManagedAdapter<O> adapter) {
            final ObjectAndAdapter<O> objectAndAdapter = new ObjectAndAdapter<O>(object, adapter);
            objectAndAdapter_ = objectAndAdapter;
            return objectAndAdapter;
        }

        private void clearObjectAndAdapter() {
            objectAndAdapter_ = null;
        }

    }

}
