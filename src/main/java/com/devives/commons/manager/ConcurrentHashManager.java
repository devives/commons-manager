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

import com.devives.commons.manager.lock.AbstractLockSource;
import com.devives.commons.manager.lock.RWLockSource;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static com.devives.commons.manager.Manager.noopHooks;
import static com.devives.commons.manager.Manager.noopManagedAdapter;

/**
 * Thread-safe concurrent implementation of {@link Manager}.
 * <p>
 * Обеспечивает межпотоковую синхронизацию создания/запуска/остановки/уничтожения объектов.
 *
 * @param <K> type of key
 * @param <O> type of managed object
 * @author Vladimir Ivanov {@code <ivvlev@devives.com>}
 */
public class ConcurrentHashManager<K, O> extends AbstractManager<K, O> {

    /**
     * Creates a thread-safe manager backed by a {@link ConcurrentHashMap} with a non-fair
     * {@link RWLockSource} for per-key locking and a noop adapter and hooks.
     */
    public ConcurrentHashManager() {
        super(new ConcurrentHashMap<>(), new RWLockSource<K>(false), noopManagedAdapter(), noopHooks());
    }

    /**
     * Creates a thread-safe manager ({@link ConcurrentHashMap}, non-fair {@link RWLockSource}) that notifies
     * the given lifecycle hooks and uses a noop managed adapter.
     *
     * @param lifecycleHooks lifecycle hooks to notify
     */
    public ConcurrentHashManager(Hooks<K, O> lifecycleHooks) {
        super(new ConcurrentHashMap<>(), new RWLockSource<K>(false), noopManagedAdapter(), lifecycleHooks);
    }

    /**
     * Creates a thread-safe manager ({@link ConcurrentHashMap}, non-fair {@link RWLockSource}) that uses the
     * given default adapter for operations not passing one and notifies noop hooks.
     *
     * @param defaultAdapter adapter used when an operation does not pass one explicitly
     */
    public ConcurrentHashManager(ManagedAdapter<O> defaultAdapter) {
        super(new ConcurrentHashMap<>(), new RWLockSource<K>(false), defaultAdapter, noopHooks());
    }

    /**
     * Creates a thread-safe manager ({@link ConcurrentHashMap}, non-fair {@link RWLockSource}) with the
     * given default adapter and lifecycle hooks.
     *
     * @param defaultAdapter adapter used when an operation does not pass one explicitly
     * @param lifecycleHooks lifecycle hooks to notify
     */
    public ConcurrentHashManager(ManagedAdapter<O> defaultAdapter, Hooks<K, O> lifecycleHooks) {
        super(new ConcurrentHashMap<>(), new RWLockSource<K>(false), defaultAdapter, lifecycleHooks);
    }

    /**
     * Creates a thread-safe manager backed by a {@link ConcurrentHashMap} with the given per-key lock
     * source and a noop adapter and hooks.
     *
     * @param lockSource provider of per-key locks for lifecycle synchronization
     */
    public ConcurrentHashManager(AbstractLockSource<K> lockSource) {
        super(new ConcurrentHashMap<>(), lockSource, noopManagedAdapter(), noopHooks());
    }

    /**
     * Creates a thread-safe manager backed by a {@link ConcurrentHashMap} with the given lock source and
     * lifecycle hooks and a noop managed adapter.
     *
     * @param lockSource     provider of per-key locks for lifecycle synchronization
     * @param lifecycleHooks lifecycle hooks to notify
     */
    public ConcurrentHashManager(AbstractLockSource<K> lockSource, Hooks<K, O> lifecycleHooks) {
        super(new ConcurrentHashMap<>(), lockSource, noopManagedAdapter(), lifecycleHooks);
    }

    /**
     * Creates a thread-safe manager backed by a {@link ConcurrentHashMap} with the given lock source and
     * default adapter and noop hooks.
     *
     * @param lockSource     provider of per-key locks for lifecycle synchronization
     * @param defaultAdapter adapter used when an operation does not pass one explicitly
     */
    public ConcurrentHashManager(AbstractLockSource<K> lockSource, ManagedAdapter<O> defaultAdapter) {
        super(new ConcurrentHashMap<>(), lockSource, defaultAdapter, noopHooks());
    }

    /**
     * Protected entry point for subclasses: creates a manager backed by a {@link ConcurrentHashMap} with
     * the full set of collaborators.
     *
     * @param lockSource     provider of per-key locks for lifecycle synchronization
     * @param defaultAdapter adapter used when an operation does not pass one explicitly
     * @param lifecycleHooks lifecycle hooks to notify
     */
    protected ConcurrentHashManager(AbstractLockSource<K> lockSource, ManagedAdapter<O> defaultAdapter, Hooks<K, O> lifecycleHooks) {
        super(new ConcurrentHashMap<>(), lockSource, defaultAdapter, lifecycleHooks);
    }

    /**
     * Обход слабосогласованного live-view {@code ConcurrentHashMap} допускает изменение множества
     * ключей во время итерации (удаление и добавление из action {@code forEach}, массовое удаление),
     * копия не нужна.
     */
    @Override
    protected final Iterable<K> keysForIteration() {
        return keySet();
    }

    @Override
    protected Collection<O> createValuesCollection(Supplier<Collection<Entry<O>>> valuesSupplier) {
        return new ValuesCollection<>(valuesSupplier);
    }

    /**
     * Потокобезопасное представление значений {@link ConcurrentHashManager}: итератор пропускает записи,
     * объект которых в момент обхода равен {@code null}, и всегда выдаёт ненулевые значения.
     *
     * @param <O> тип управляемого объекта
     */
    protected static class ValuesCollection<O> extends AbstractManager.ValuesCollection<O> {

        /**
         * Создаёт представление над коллекцией записей, возвращаемой {@code valuesSupplier}.
         *
         * @param valuesSupplier поставщик живой коллекции записей
         */
        public ValuesCollection(Supplier<Collection<Entry<O>>> valuesSupplier) {
            super(valuesSupplier);
        }

        @Override
        public Iterator<O> iterator() {
            return new ValuesIterator<O>(values().iterator());
        }

        /**
         * Итератор гарантирует not-null значения при переборе.
         * <pre>{@code
         * manager.values().forEach((v) -> Assertions.assertNotNull(v));
         * }</pre>
         *
         * @param <O> тип элемента коллекции.
         */
        private static class ValuesIterator<O> implements Iterator<O> {
            private final Iterator<Entry<O>> iterator_;
            private O nextValue_;

            public ValuesIterator(Iterator<Entry<O>> iterator) {
                iterator_ = Objects.requireNonNull(iterator);
                fillNextValue();
            }

            @Override
            public boolean hasNext() {
                return nextValue_ != null;
            }

            @Override
            public O next() {
                if (nextValue_ == null) {
                    throw new NoSuchElementException();
                }
                final O value = nextValue_;
                nextValue_ = null;
                // Keep one-element look-ahead to match ConcurrentHashMap iterator behavior.
                fillNextValue();
                return value;
            }

            private void fillNextValue() {
                while (nextValue_ == null && iterator_.hasNext()) {
                    Entry<O> entry = iterator_.next();
                    if (entry != null) {
                        O value = entry.getObject();
                        if (value != null) {
                            nextValue_ = value;
                        }
                    }
                }
            }
        }
    }

}
