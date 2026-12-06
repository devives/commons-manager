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

import java.util.Objects;
import java.util.stream.Stream;

/**
 * Container for the original cause of a refused object closing.
 * <p>
 * Thrown by {@link ManagedAdapter#stopObject(Object)} to abort the deinitialization of the object.
 * The exception itself is a control-flow marker: the manager uses it to distinguish a controlled
 * refusal from a stop failure, then propagates the <em>cause</em> to the caller.
 * <p>
 * When this exception is thrown, {@link AbstractManager} keeps the entry in the manager, does not call
 * {@link ManagedAdapter#destroyObject(Object)}, skips {@link Manager.Hooks#onObjectStopped(Object)} and
 * rethrows the cause from {@link AbstractManager#doDeinitializeEntry(Object, AbstractManager.Entry)}.
 * {@link Manager.Hooks#onObjectFailure(Object, Throwable)} is notified with this exception as the
 * throwable: every stop-phase termination — a failure or a refusal — is reported through it.
 * <p>
 * The refusal cancels an operation only where there is something to cancel (deinitialization). On the
 * rollback paths of a failed start or initialization ({@link AbstractManager#doStartObject(Object, ManagedAdapter)},
 * {@link AbstractManager#doInitializeEntry(Object, AbstractManager.Entry, ObjectFactory, ManagedAdapter)})
 * the entry is never published and must be destroyed: the refusal is unwrapped to its cause and handled
 * as an ordinary stop failure, reported via {@link Manager.Hooks#onObjectFailure(Object, Throwable)} and
 * attached as suppressed to the original initialization error.
 */
public class AbortClosingObjectException extends ManagerException {

    private static final long serialVersionUID = 4711506479552900176L;

    /**
     * Constructs a refusal container with the mandatory original cause.
     *
     * @param cause the original cause of the refusal, must not be {@code null}
     * @throws NullPointerException if {@code cause} is {@code null}
     */
    public AbortClosingObjectException(Throwable cause) {
        super(Objects.requireNonNull(cause, "cause"));
    }

    public static Throwable unwrapCause(AbortClosingObjectException ace) {
        final Throwable cause = ace.getCause();
        // Переносим только недостижимые из cause экземпляры: иначе addSuppressed замыкает граф
        // (обёртка хука, чьё cause — сам ace) либо дублирует перенос при повторном отказе тем же
        // экземпляром. Тот же guard, что TryScope.notLinked в commons-lang.
        Stream.of(ace.getSuppressed()).forEach(suppressed -> {
            if (!ExceptionUtils.isEqualOrReferenced(cause, suppressed) && !ExceptionUtils.isEqualOrReferenced(suppressed, cause)) {
                cause.addSuppressed(suppressed);
            }
        });
        return cause;
    }
}
