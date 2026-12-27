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

/**
 * Object lifecycle management adapter.
 * <p>
 * Brings the object's life cycle to the life cycle of objects managed by the manager.
 *
 * @param <O> type of the object.
 */
public interface ManagedAdapter<O> {

    /**
     * Starts the object. Called by the manager in the start phase of the key's lifecycle transition,
     * after {@link Manager.Hooks#onObjectStarting(Object)} and before
     * {@link Manager.Hooks#onObjectStarted(Object)}, while the manager holds the write lock for the key.
     *
     * @param object the object to start
     * @throws Exception if the start failed — {@link Manager.Hooks#onObjectFailure(Object, Throwable)}
     *                   is notified, the entry is removed from the manager, the object is destroyed,
     *                   and the exception propagates to the caller of the operation as-is (the
     *                   transition is rolled back)
     */
    void startObject(O object) throws Exception;

    /**
     * Stops the object. Called by the manager in the stop phase of the key's lifecycle transition,
     * after {@link Manager.Hooks#onObjectStopping(Object)} and before
     * {@link Manager.Hooks#onObjectStopped(Object)}, in the same collecting scope.
     *
     * @param object the object to stop
     * @throws StopRefusedException if the object cannot be closed right now — the removal is
     *                   cancelled: the entry stays in the manager, {@link #destroyObject(Object)} and
     *                   {@link Manager.Hooks#onObjectStopped(Object)} are skipped, the refusal itself
     *                   is notified via {@link Manager.Hooks#onObjectFailure(Object, Throwable)}, and
     *                   the original cause of the exception propagates to the caller of the operation
     * @throws Exception if the stop failed — the exception is aggregated with the other stop-phase
     *                   exceptions and propagated to the caller of the operation as-is. The removal is
     *                   not cancelled; the failure is notified via
     *                   {@link Manager.Hooks#onObjectFailure(Object, Throwable)} on the deinitialization
     *                   path as well as during rollback of a failed initialization
     */
    void stopObject(O object) throws StopRefusedException, Exception;

    /**
     * Destroys the object, releasing its resources. The default implementation does nothing.
     * <p>
     * Called by the manager in the destroy phase of a lifecycle transition, when the object is being
     * dropped — after the entry has been removed from the manager (on a creation-phase rollback the
     * entry was never published) — in the collecting scope shared with
     * {@link Manager.Hooks#onObjectDestroying(Object)} and {@link Manager.Hooks#onObjectDestroyed(Object)}.
     *
     * @param object the object to destroy
     * @throws Exception if the destroy failed — the exception is aggregated with the other
     *                   destroy-phase exceptions and thrown to the caller of the operation as-is.
     *                   The removal is not undone
     */
    default void destroyObject(O object) throws Exception {

    }

}
