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
 * Signals an error in a {@link Manager} operation: an object requested by an absent key, a reentrant
 * modification of a key that is in a lifecycle transition on the calling thread, or a failure collected
 * from the start/stop/destroy phases while removing objects. When the operation wraps a user callback or a
 * lifecycle failure, that failure is carried as the exception's cause.
 */
public class ManagerException extends Exception {

    private static final long serialVersionUID = 5834876248573764686L;

    /**
     * Constructs an exception with the specified detail message.
     *
     * @param message the detail message
     */
    public ManagerException(String message) {
        super(message);
    }

    /**
     * Constructs an exception with the specified detail message and cause.
     *
     * @param message the detail message
     * @param cause   the cause (may be {@code null})
     */
    public ManagerException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Constructs an exception with the specified cause.
     *
     * @param cause the cause (may be {@code null})
     */
    public ManagerException(Throwable cause) {
        super(cause);
    }

}
