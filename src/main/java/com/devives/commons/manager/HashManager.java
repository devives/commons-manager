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

import java.util.ArrayList;
import java.util.HashMap;

import static com.devives.commons.manager.Manager.*;
/**
 * Single-thread implementation of {@link Manager}.
 *
 * @param <K> type of key
 * @param <O> type of managed object
 * @author Vladimir Ivanov {@code <ivvlev@devives.com>}
 */
public class HashManager<K, O> extends AbstractManager<K, O> {

    /**
     * Creates a single-threaded manager backed by a {@link HashMap} with no locking and a noop adapter and hooks.
     */
    public HashManager() {
        super(new HashMap<>());
    }

    /**
     * Creates a single-threaded manager ({@link HashMap}, no locking) that notifies the given lifecycle
     * hooks and uses a noop managed adapter.
     *
     * @param lifecycleHooks lifecycle hooks to notify
     */
    public HashManager(Hooks<K, O> lifecycleHooks) {
        super(new HashMap<>(), noopLockSource(), noopManagedAdapter(), lifecycleHooks);
    }

    /**
     * Creates a single-threaded manager ({@link HashMap}, no locking) that uses the given default adapter
     * for operations not passing one and notifies noop hooks.
     *
     * @param defaultAdapter adapter used when an operation does not pass one explicitly
     */
    public HashManager(ManagedAdapter<O> defaultAdapter) {
        super(new HashMap<>(), noopLockSource(), defaultAdapter, noopHooks());
    }

    /**
     * Creates a single-threaded manager ({@link HashMap}, no locking) with the given default adapter and
     * lifecycle hooks.
     *
     * @param defaultAdapter adapter used when an operation does not pass one explicitly
     * @param lifecycleHooks lifecycle hooks to notify
     */
    public HashManager(ManagedAdapter<O> defaultAdapter, Hooks<K, O> lifecycleHooks) {
        super(new HashMap<>(), noopLockSource(), defaultAdapter, lifecycleHooks);
    }

    /**
     * Обход мутирует внутреннюю карту (action {@code forEach} и массовое удаление удаляют ключи),
     * поэтому реализация возвращает снимок множества ключей: обход live-view {@code HashMap}
     * бросил бы {@code ConcurrentModificationException}.
     */
    @Override
    protected final Iterable<K> keysForIteration() {
        return new ArrayList<>(keySet());
    }

}
