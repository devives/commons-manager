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
package com.devives.commons.manager.lifecycle;

import com.devives.commons.lang.ExceptionUtils;
import com.devives.commons.lang.function.FailableConsumer;
import com.devives.commons.lang.reflection.ProxyBuilder;
import com.devives.commons.manager.AbortClosingObjectException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

public class LifeCycleManagerTest {

    private final ServerContext serverContext = new ServerContextImpl();

    @Test
    public void create_ActiveSession_NoExceptions() throws Exception {
        forTestManager(manager -> {
            AbstractSession session1 = manager.create(new ActiveSessionFactory(serverContext));
            Assertions.assertInstanceOf(ActiveSession.class, session1);
            Assertions.assertTrue(session1.getId().startsWith("A-"));
            Assertions.assertEquals(session1, manager.get(session1.getId()));
            Assertions.assertEquals(1, manager.size());
        });
    }

    @Test
    public void isStarted_ActiveSession_exceptionThrow() throws Exception {
        forTestManager(manager -> {
            try (AbstractSession session1 = manager.create(new ActiveSessionFactory(serverContext))) {
                Assertions.assertTrue(session1.isStarted());
            }
        });
    }

    @Test
    public void isStopped_ActiveSession_exceptionThrow() throws Exception {
        forTestManager(manager -> {
            AbstractSession session1 = manager.create(new ActiveSessionFactory(serverContext));
            session1.close();
            Assertions.assertTrue(session1.isStopped());
        });
    }

    @Test
    public void runInSessionThread_ActiveSession_exceptionThrow() throws Exception {
        forTestManager(manager -> {
            try (AbstractSession session1 = manager.create(new ActiveSessionFactory(serverContext))) {
                session1.runInSessionThread(() ->
                        Logger.getLogger(LifeCycleManagerTest.class.getCanonicalName()).info("Some work in Thread = " + Thread.currentThread().getName())
                ).get();
            }
        });
    }

    @Test
    public void runInSessionThread_PassiveSession_exceptionThrow() throws Exception {
        forTestManager(manager -> {
            try (AbstractSession session1 = manager.create(new PassiveSessionFactory(serverContext))) {
                session1.runInSessionThread(() ->
                        Logger.getLogger(LifeCycleManagerTest.class.getCanonicalName()).info("Some work in Thread = " + Thread.currentThread().getName())
                ).get();
            }
        });
    }


    @Test
    public void create_PassiveSession_NoExceptions() throws Exception {
        forTestManager(manager -> {
            AbstractSession session1 = manager.create(new PassiveSessionFactory(serverContext));
            Assertions.assertInstanceOf(PassiveSession.class, session1);
            Assertions.assertTrue(session1.getId().startsWith("P-"));
            Assertions.assertEquals(session1, manager.get(session1.getId()));
            Assertions.assertEquals(1, manager.size());
        });
    }

    @Test
    public void isActive_PassiveSession_exceptionThrow() throws Exception {
        forTestManager(manager -> {
            try (AbstractSession session2 = manager.create(new PassiveSessionFactory(serverContext))) {
                Assertions.assertTrue(session2.isStarted());
            }
        });
    }

    @Test
    public void close_PassiveSession_exceptionThrow() throws Exception {
        forTestManager(manager -> {
            AbstractSession session2 = manager.create(new PassiveSessionFactory(serverContext));
            session2.close();
            Assertions.assertTrue(session2.isStopped());
            Assertions.assertTrue(manager.isEmpty());
        });
    }

    /**
     * Сессии из разных фабрик не зависят друг от друга: у каждой фабрики свой executor.
     * <p>
     * Executor принадлежит фабрике (одна фабрика — одна сессия): несколько сессий одной фабрики
     * делят её executor, и закрытие первой гасит его для всех — этот сценарий намеренно вне
     * контракта и настоящим тестом не покрывается.
     */
    @Test
    public void create_TwoActiveSessionsFromSeparateFactories_closeOfOneDoesNotBreakAnother() throws Exception {
        forTestManager(manager -> {
            AbstractSession session1 = manager.create(new ActiveSessionFactory(serverContext));
            AbstractSession session2 = manager.create(new ActiveSessionFactory(serverContext));

            Assertions.assertTrue(session1.isStarted());
            Assertions.assertTrue(session2.isStarted());

            session1.close();

            Assertions.assertFalse(session1.isStarted());
            Assertions.assertTrue(session2.isStarted());
            session2.runInSessionThread(() -> {
            }).get();
            session2.close();
            Assertions.assertFalse(session2.isStarted());

        });
    }

    /**
     * Закрытие зависшей/работающей сессии.
     */
    @Test
    @Timeout(10)
    public void closeHungSession() throws Exception {
        forTestManager(manager -> {
            final ActiveSessionFactory factory = new ActiveSessionFactory(serverContext, 300L);
            final AbstractSession session1 = manager.create(factory);

            Assertions.assertTrue(session1.isStarted());

            // Держим поток сессии занятым, пока тест не разрешит завершение.
            final CountDownLatch sessionHold = new CountDownLatch(1);
            final Future<?> sessionWork = session1.runInSessionThread(() -> {
                try {
                    sessionHold.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            try {
                // Первая попытка закрытия упирается в таймаут остановки: сессия остаётся в менеджере.
                Assertions.assertThrows(TimeoutException.class, session1::close);
                Assertions.assertTrue(session1.isStarted());
            } finally {
                sessionHold.countDown();
            }
            // Дожидаемся завершения работы потока сессии, чтобы executor освободился.
            sessionWork.get(5, TimeUnit.SECONDS);

            final AbstractSession session2 = manager.get(session1.getId());
            Assertions.assertEquals(session1, session2);
            // Вторая попытка закрытия выполняется штатно: executor свободен, остановка проходит,
            // запись удаляется. Ассерты ловят регрессию «close() стал no-op после отказа».
            session1.close();
            Assertions.assertTrue(session1.isStopped());
            Assertions.assertTrue(manager.isEmpty());
        });
    }



    private static void forTestManager(FailableConsumer<LifeCycleManager<AbstractSession>> consumer) throws Exception {
        LifeCycleManager<AbstractSession> manager = new LifeCycleManager<>();
        try {
            consumer.accept(manager);
        } finally {
            manager.close();
        }
    }

    private interface ServerContext {

        DataSource acquireDataSource();

        void releaseDataSource(DataSource dataSource);

    }

    private static class ServerContextImpl implements ServerContext {

        private final AtomicLong referenceCounter_ = new AtomicLong(0);
        private final DataSource dataSource_;

        public ServerContextImpl() {
            dataSource_ = ProxyBuilder.forClasses(DataSource.class).setTarget(new Object() {
                public Connection getConnection() throws SQLException {
                    return ProxyBuilder.forClasses(Connection.class).setTarget(new AutoCloseable() {
                        @Override
                        public void close() throws Exception {

                        }
                    }).build();
                }
            }).build();
        }

        @Override
        public DataSource acquireDataSource() {
            referenceCounter_.incrementAndGet();
            return dataSource_;
        }

        @Override
        public void releaseDataSource(DataSource dataSource) {
            referenceCounter_.decrementAndGet();
        }

    }

    /**
     *LifeCycleFactory<String, AbstractSession, ConcurrentLifeCycleManager<AbstractSession>>
     */
    private static abstract class SessionFactoryAbst
            implements KeyedObjectFactory<Object, AbstractSession, LifeCycleManager<AbstractSession>> {

        protected final static AtomicLong SEQUENCE = new AtomicLong(0);
        protected final String keyPrefix_;
        protected final ServerContext serverContext_;

        public SessionFactoryAbst(String keyPrefix, ServerContext serverContext) {
            keyPrefix_ = Objects.requireNonNull(keyPrefix);
            serverContext_ = Objects.requireNonNull(serverContext);
        }

        public String buildKey() {
            return keyPrefix_ + SEQUENCE.incrementAndGet();
        }
    }

    private static class ActiveSessionFactory extends SessionFactoryAbst {

        private static final long DEFAULT_STOP_TIMEOUT_MILLIS = 2000L;

        private final ExecutorService executor_ = Executors.newSingleThreadExecutor();
        private final long stopTimeoutMillis_;

        public ActiveSessionFactory(ServerContext serverContext) {
            this(serverContext, DEFAULT_STOP_TIMEOUT_MILLIS);
        }

        public ActiveSessionFactory(ServerContext serverContext, long stopTimeoutMillis) {
            super("A-", serverContext);
            stopTimeoutMillis_ = stopTimeoutMillis;
        }

        @Override
        public AbstractSession createObject(Object key, LifeCycleManager<AbstractSession> manager) throws Exception {
            return new ActiveSession(String.valueOf(key), serverContext_.acquireDataSource(), executor_, manager::remove);
        }

        @Override
        public void startObject(AbstractSession session) throws Exception {
            Future<?> future = executor_.submit(() -> {
                ExceptionUtils.passChecked(session::start);
            });
            future.get();
        }

        @Override
        public void stopObject(AbstractSession session) throws Exception {
            Future<?> future = executor_.submit(() -> {
                ExceptionUtils.passChecked(session::stop);
            });
            try {
                future.get(stopTimeoutMillis_, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // Отменяю асинхронный таск Executor'а.
                future.cancel(false);
                throw new AbortClosingObjectException(e);
            }
        }

        @Override
        public void destroyObject(AbstractSession object) throws Exception {
            ActiveSession session = (ActiveSession) object;
            serverContext_.releaseDataSource(session.dataSource_);
            session.executorService_.shutdown();
            super.destroyObject(object);
        }

    }

    /**
     *
     */
    private static class PassiveSessionFactory extends SessionFactoryAbst {

        public PassiveSessionFactory(ServerContext serverContext) {
            super("P-", serverContext);
        }

        @Override
        public AbstractSession createObject(Object key, LifeCycleManager<AbstractSession> manager) throws Exception {
            return new PassiveSession(String.valueOf(key), serverContext_.acquireDataSource(), manager::remove);
        }

        @Override
        public void startObject(AbstractSession session) throws Exception {
            session.start();
        }

        @Override
        public void stopObject(AbstractSession session) throws Exception {
            session.stop();
        }

        @Override
        public void destroyObject(AbstractSession object) throws Exception {
            serverContext_.releaseDataSource(object.dataSource_);
            super.destroyObject(object);
        }
    }

    private interface Session extends AutoCloseable {

        String getId();

        String getSecret();
    }

    /**
     *
     */
    private static abstract class AbstractSession extends SynchronizedManagedAbst<AbstractSession> implements Session {

        private static final long serialVersionUID = -6525641918910398844L;
        private final String id_;
        private final String secret_ = UUID.randomUUID().toString();
        protected final DataSource dataSource_;

        public AbstractSession(String id, DataSource dataSource, FailableConsumer<AbstractSession> removeCallback) {
            super(removeCallback);
            id_ = Objects.requireNonNull(id);
            dataSource_ = Objects.requireNonNull(dataSource);
        }

        public String getId() {
            return id_;
        }

        public String getSecret() {
            return secret_;
        }

        public abstract Future<?> runInSessionThread(Runnable runnable);

        @Override
        protected boolean isStarted() {
            return super.isStarted();
        }

        @Override
        protected boolean isStopped() {
            return super.isStopped();
        }
    }

    /**
     *
     */
    private static final class ActiveSession extends AbstractSession {

        private final ExecutorService executorService_;

        public ActiveSession(String id,
                             DataSource dataSource,
                             ExecutorService executorService,
                             FailableConsumer<AbstractSession> closer) {
            super(id, dataSource, closer);
            executorService_ = Objects.requireNonNull(executorService);
        }

        @Override
        protected void onStart() throws Exception {
            Logger.getLogger(getClass().getCanonicalName()).info("Thread = " + Thread.currentThread().getName());
        }

        @Override
        protected void onStop() throws Exception {
            Logger.getLogger(getClass().getCanonicalName()).info("Thread = " + Thread.currentThread().getName());
        }

        public Future<?> runInSessionThread(Runnable runnable) {
            return executorService_.submit(runnable);
        }
    }

    /**
     *
     */
    private static final class PassiveSession extends AbstractSession {

        public PassiveSession(String id, DataSource dataSource, FailableConsumer<AbstractSession> removeCallback) {
            super(id, dataSource, removeCallback);
        }

        public Future<?> runInSessionThread(Runnable runnable) {
            CompletableFuture<?> future = new CompletableFuture<>();
            try {
                runnable.run();
                future.complete(null);
            } catch (Exception e) {
                future.completeExceptionally(e);
            }
            return future;
        }

        @Override
        protected void onStart() throws Exception {
            Logger.getLogger(getClass().getCanonicalName()).info("Thread = " + Thread.currentThread().getName());
        }

        @Override
        protected void onStop() throws Exception {
            Logger.getLogger(getClass().getCanonicalName()).info("Thread = " + Thread.currentThread().getName());
        }
    }

}
