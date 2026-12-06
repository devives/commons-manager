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
import com.devives.commons.listener.ListenersBuilder;
import com.devives.commons.publisher.Publisher;
import com.devives.commons.publisher.Publishers;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Object manager with usage counting.
 *
 * @param <K> key type.
 * @param <O> managed object type.
 */
public class UsageCountingManager<K, O> {

    private final InternalManager<K, O> internalManager_;

    /**
     * Создаёт менеджер с собственным синхронизированным издателем событий {@link Listener}
     * и адаптером жизненного цикла по умолчанию.
     */
    public UsageCountingManager() {
        this(new InternalManager<K, O>(Publishers
                .<UsageCountingManager.Listener<O>>builder()
                .listeners(ListenersBuilder::setSynchronized)
                .build()));
    }

    /**
     * Создаёт менеджер с собственным синхронизированным издателем событий {@link Listener}.
     *
     * @param defaultAdapter адаптер жизненного цикла объектов по умолчанию.
     */
    public UsageCountingManager(ManagedAdapter<O> defaultAdapter) {
        this(new InternalManager<K, O>(Publishers
                .<UsageCountingManager.Listener<O>>builder()
                .listeners(ListenersBuilder::setSynchronized)
                .build(), defaultAdapter));
    }

    /**
     * Создаёт менеджер с явными издателем событий и адаптером по умолчанию.
     *
     * @param publisher      издатель событий {@link Listener}.
     * @param defaultAdapter адаптер жизненного цикла объектов по умолчанию.
     */
    public UsageCountingManager(Publisher<UsageCountingManager.Listener<O>> publisher, ManagedAdapter<O> defaultAdapter) {
        this(new InternalManager<K, O>(publisher, defaultAdapter));
    }

    /**
     * Внутренний конструктор для наследников: принимает уже настроенный внутренний менеджер.
     *
     * @param internalManager внутренний менеджер, которому делегируются операции.
     */
    protected UsageCountingManager(InternalManager<K, O> internalManager) {
        internalManager_ = Objects.requireNonNull(internalManager, "internalManager");
    }

    /**
     * Возвращает объект соответствующий указанному ключу. Перед возвращением объекта увеличивает счётчик использований объекта.
     *
     * @param key ключ объекта
     * @return объект соответствующий ключу
     * @throws ManagerException Если объект с указанным ключом отсутствует в менеджере.
     */
    public O acquire(K key) throws ManagerException {
        return internalManager_.get(key);
    }

    /**
     * Возвращает существующий или новый объект, соответствующий указанному ключу.
     *
     * @param key     ключ объекта.
     * @param factory фабрика объекта.
     * @return объект соответствующий ключу.
     */
    public O acquire(K key, Function<K, O> factory) {
        return internalManager_.computeIfAbsent(key, factory);
    }

    /**
     * Возвращает существующий или новый объект, соответствующий указанному ключу.
     *
     * @param key     ключ объекта.
     * @param factory фабрика объекта.
     * @return объект соответствующий ключу.
     */
    public O acquire(K key, ObjectFactory<O> factory) {
        return internalManager_.computeIfAbsent(key, factory);
    }

    /**
     * Возвращает существующий или новый объект, соответствующий указанному ключу.
     *
     * @param key     ключ объекта.
     * @param factory фабрика объекта.
     * @return объект соответствующий ключу.
     */
    public O acquire(K key, ManagedFactory<O> factory) {
        return internalManager_.computeIfAbsent(key, factory);
    }

    /**
     * Возвращает существующий или новый объект, соответствующий указанному ключу.
     *
     * @param key     ключ объекта.
     * @param factory фабрика объекта.
     * @param adapter адаптер жизненного цикла объекта к жизненному циклу управляемых объектов менеджера.
     * @return объект соответствующий ключу.
     */
    public O acquire(K key, ObjectFactory<O> factory, ManagedAdapter<O> adapter) {
        return internalManager_.computeIfAbsent(key, factory, adapter);
    }

    /**
     * Метод перебора всех объектов менеджера — holding-аналог
     * {@link Manager#forEach(java.util.function.BiConsumer)}: на время {@code visitor} каждый
     * объект удержан счётчиком использований.
     * <p>
     * На время выполнения метода {@code visitor} увеличивается счётчик использований объекта. За счёт этого гарантируется,
     * что объект не будет остановлен до завершения {@code visitor} со стороны автоматической выгрузки при обнулении
     * счётчика в {@link #release(Object)}.
     * <p>
     * Явные операции {@link #remove(Object)}, {@link #removeAll()}, {@link #clear()} — и замена объекта операцией
     * {@code put} — счётчик использований не учитывают и останавливают объект независимо от числа удержаний.
     * Это административные операции: они имеют приоритет над удержаниями, и полагаться на живость объекта
     * в {@code visitor} при параллельных явных удалениях нельзя (CM-35).
     *
     * @param visitor визитёр, вызываемый для каждого объекта в менеджере.
     */
    public void forEach(Consumer<O> visitor) {
        internalManager_.keySet().forEach((key) -> {
            O object = internalManager_.getIfPresent(key);
            if (object != null) {
                // Usage count was increased if object returned.
                try {
                    visitor.accept(object);
                } finally {
                    internalManager_.release(key);
                }
            }
        });
    }

    /**
     * Возвращает множество объектов, содержащихся в менеджере.
     * <p>
     * Множество не изменяемое.
     *
     * @return множество ключей менеджера.
     */
    public Set<K> keySet() {
        return internalManager_.keySet();
    }

    /**
     * Возвращает коллекцию объектов, содержащихся в менеджере.
     * <p>
     * Обращение к элементам коллекции не увеличивает счётчик использования. Состояние объекта не гарантируется.
     * Объект может быть остановлен и/или выброшен из менеджера сразу после получения ссылки на объект.
     * <p>
     * Коллекция не изменяемая.
     *
     * @return коллекция объектов, содержащихся в менеджере.
     */
    public Collection<O> values() {
        return internalManager_.values();
    }

    /**
     * Уменьшает счётчик использований объекта, соответствующего ключу {@code key}.
     * <p>
     * Токеном удержания является только ключ: метод заново находит запись по {@code key} и не сверяет
     * идентичность ранее удерживаемого объекта. Удержание не переживает {@link #remove(Object)}
     * (а также {@link #removeAll()}, {@link #clear()} и замену объекта операцией {@code put}):
     * если к моменту вызова запись по ключу отсутствует — бросается {@link NullPointerException};
     * если ключ к этому моменту занят новым объектом — счётчик списывается с новой записи,
     * а при {@code isRemoveUnusedObjects()} обнуление может остановить новый объект, который
     * в этот момент удерживается другим потребителем (CM-05).
     * <p>
     * Корректный порядок: каждый {@code acquire} должен быть закрыт {@code release} до удаления
     * или замены объекта по тому же ключу.
     *
     * @param key ключ.
     * @throws NullPointerException если запись по ключу отсутствует в менеджере.
     */
    public void release(K key) {
        internalManager_.release(key);
    }

    /**
     * Removes a key and its corresponding object from the manager.
     *
     * @param key key
     * @return instance of {@code O} or {@code null}.
     */
    public O remove(K key) {
        return internalManager_.remove(key);
    }

    /**
     * Remove all instances from manager.
     *
     * @return a list containing all removed instances.
     */
    public List<O> removeAll() {
        return internalManager_.removeAll();
    }

    /**
     * Remove all instances from manager.
     */
    public void clear() {
        internalManager_.clear();
    }

    /**
     * Проверяет, является ли менеджер пустым.
     *
     * @return {@code true}, если менеджер не содержит объектов, иначе {@code false}.
     */
    public boolean isEmpty() {
        return internalManager_.isEmpty();
    }

    /**
     * Возвращает количество объектов, содержащихся в менеджере.
     *
     * @return количество объектов.
     */
    public int size() {
        return internalManager_.size();
    }

    /**
     * Флаг указывает, что менеджер удаляет объект при обнулении числа его использований.
     *
     * @return {@code true}, если объект удаляется, иначе {@code false}
     */
    public boolean isRemoveUnusedObjects() {
        return internalManager_.isRemoveUnusedObjects();
    }

    /**
     * Устанавливает значение свойства {@link #isRemoveUnusedObjects()}.
     *
     * @param value новое значение.
     */
    public void setRemoveUnusedObjects(boolean value) {
        internalManager_.setRemoveUnusedObjects(value);
    }

    /**
     * Добавляет слушателя в коллекцию слушателей событий менеджера.
     *
     * @param listener слушатель.
     */
    public void addListener(UsageCountingManager.Listener<O> listener) {
        internalManager_.addListener(listener);
    }

    /**
     * Удаляет слушателя из коллекции слушателей событий менеджера.
     *
     * @param listener слушатель.
     */
    public void removeListener(UsageCountingManager.Listener<O> listener) {
        internalManager_.removeListener(listener);
    }

    /**
     * Интерфейс слушателя событий менеджера
     *
     * @param <O> тип объектов менеджера.
     */
    public interface Listener<O> extends java.util.EventListener {

        /**
         * Вызывается после добавления объекта в менеджер и запуска объекта.
         *
         * @param object добавленный объект
         */
        void afterAddItem(O object);

        /**
         * Вызывается после фазы остановки объекта и до удаления записи из менеджера. Событие
         * публикуется и когда остановка завершилась ошибкой (ошибки агрегируются после уведомления).
         * Не вызывается при отказе адаптера от закрытия ({@link AbortClosingObjectException}):
         * удаление отменено, объект остаётся в менеджере.
         *
         * @param object удаляемый объект
         */
        void beforeRemoveItem(O object);
    }

    /**
     * Внутренний менеджер-делегат, которым управляет {@link UsageCountingManager}: расширяет
     * {@link ConcurrentHashManager} учётом числа использований на запись
     * ({@link InternalManager.CountingEntry}), флагом автоматической выгрузки неиспользуемых и
     * публикацией {@link UsageCountingManager.Listener событий}.
     *
     * @param <K> тип ключа
     * @param <O> тип управляемого объекта
     */
    protected static class InternalManager<K, O> extends ConcurrentHashManager<K, O> {
        private volatile boolean removeUnusedObjects_ = true;
        private final Publisher<UsageCountingManager.Listener<O>> publisher_;

        /**
         * Создаёт менеджер с данным издателем событий и адаптером по умолчанию.
         *
         * @param publisher издатель событий {@link Listener}.
         */
        public InternalManager(Publisher<UsageCountingManager.Listener<O>> publisher) {
            publisher_ = Objects.requireNonNull(publisher, "publisher");
        }

        /**
         * Создаёт менеджер с данным издателем событий и адаптером по умолчанию.
         *
         * @param publisher      издатель событий {@link Listener}.
         * @param defaultAdapter адаптер жизненного цикла объектов по умолчанию.
         */
        public InternalManager(Publisher<UsageCountingManager.Listener<O>> publisher, ManagedAdapter<O> defaultAdapter) {
            super(defaultAdapter);
            publisher_ = Objects.requireNonNull(publisher, "publisher");
        }

        /**
         * Возвращает признак автоматической выгрузки неиспользуемых объектов.
         *
         * @return {@code true}, если объекты с обнулённым счётчиком использований автоматически выгружаются.
         */
        public boolean isRemoveUnusedObjects() {
            return removeUnusedObjects_;
        }

        /**
         * Включает или выключает автоматическую выгрузку объектов с обнулённым счётчиком использований.
         *
         * @param removeUnusedObjects {@code true} — выгрузка включена.
         */
        public void setRemoveUnusedObjects(boolean removeUnusedObjects) {
            removeUnusedObjects_ = removeUnusedObjects;
        }

        /**
         * Добавляет слушателя событий счётчика использований.
         *
         * @param listener слушатель.
         */
        public void addListener(UsageCountingManager.Listener<O> listener) {
            publisher_.getListeners().add(listener);
        }

        /**
         * Удаляет слушателя событий счётчика использований.
         *
         * @param listener слушатель.
         */
        public void removeListener(UsageCountingManager.Listener<O> listener) {
            publisher_.getListeners().remove(listener);
        }

        @Override
        @SuppressWarnings("unchecked")
        protected <E extends Entry<O>> E newEntry() {
            return (E) new CountingEntry<O>();
        }

        @Override
        protected void onEntryAdded(Entry<O> entry) {
            ((CountingEntry<O>) entry).incUsages();
            publisher_.publish(listener -> listener.afterAddItem(entry.getObject()));
        }

        @Override
        protected void onEntryRemoving(Entry<O> entry) {
            publisher_.publish(listener -> listener.beforeRemoveItem(entry.getObject()));
        }

        /**
         * Метод увеличивает счётчик использований объекта.
         * <p>
         * Метод выполняется внутри блока с установленной блокировкой на чтение.
         *
         * @param entry the record
         */
        @Override
        protected void onEntryGot(Entry<O> entry) {
            ((CountingEntry<O>) entry).incUsages();
        }

        /**
         * Уменьшает число использований.
         * <p>
         * Если установлено свойство {@link #isRemoveUnusedObjects}, при уменьшении счётчика до "0", удаляет объект из
         * менеджера.
         * <p>
         * Выпуск того же ключа из уведомления {@code onEntryGot} отклоняется: поток уже держит read-лок
         * ключа, а путь выгрузки до {@code doRemoveEntry} переходит на write-лок — запрос остановился бы
         * навсегда (self-deadlock write-over-read, CM-09): такой запрос отклоняется
         * {@code ManagerException} (пробрасывается как unchecked).
         *
         * @param key ключ
         */
        public final void release(K key) {
            try {
                // Отклонение до захвата лока: checked ManagerException оборачивается нижним catch.
                assertKeyNotInEntryGotCallback(key);
                withKeyLock(key, entryLock -> withReadLock(entryLock, () -> {
                    final CountingEntry<O> entry = (CountingEntry<O>) internalGetEntryIfPresent(key);
                    Objects.requireNonNull(entry, String.format("Key '%s' not present in manager.", key));
                    final long usages = entry.decUsages();
                    if (usages == 0 && isRemoveUnusedObjects()) {
                        // Выгрузка неиспользуемого: read -> write -> back, машина в withUpgradedLock (CM-15).
                        return withUpgradedLock(entryLock, () -> canRemoveUnused(entry) ? doRemoveEntry(key, entry) : null);
                    }
                    return null;
                }));
            } catch (Exception e) {
                throw ExceptionUtils.asUnchecked(e);
            }
        }

        /**
         * Выполняет проверку условия, при котором производится удаление не используемого элемента.
         *
         * @param entry запись элемента.
         * @return true, если необходимо удалить, иначе false.
         */
        protected boolean canRemoveUnused(CountingEntry<O> entry) {
            return entry.getUsages() == 0;
        }

        /**
         * Запись элемента, несущая счётчик использований объекта — основа решения о его выгрузке.
         *
         * @param <I> тип управляемого объекта.
         */
        protected static class CountingEntry<I> extends Entry<I> {
            private final AtomicInteger usageCounter = new AtomicInteger();

            /**
             * Создаёт запись со счётчиком использований, равным нулю.
             */
            protected CountingEntry() {
            }

            /**
             * Возвращает текущее значение счётчика использований.
             *
             * @return текущее значение счётчика использований.
             */
            public int getUsages() {
                return usageCounter.get();
            }

            /**
             * Увеличивает счётчик использований на единицу.
             *
             * @return новое значение счётчика.
             */
            public int incUsages() {
                return usageCounter.incrementAndGet();
            }

            /**
             * Уменьшает счётчик использований на единицу.
             *
             * @return новое значение счётчика.
             * @throws RuntimeException если счётчик уже равен нулю — уход в минус означает потерянное удержание.
             */
            public int decUsages() {
                // Счетчик не может уйти в минус. Если ушел - где-то проглядели
                return usageCounter.accumulateAndGet(-1, (x, dx) -> {
                    if (x == 0) {
                        throw new RuntimeException("Counter can not be lower zero.");
                    }
                    return x + dx;
                });
            }

        }
    }
}
