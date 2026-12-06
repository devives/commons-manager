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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Журнальные тесты порядка вызовов адаптера и {@link Manager.Hooks} на путях останова и уничтожения
 * {@link AbstractManager} (аудит-находки CM-03, CM-13). Проверяются зафиксированные контракты:
 * <ul>
 *     <li>освобождение безусловно: падение хука {@code onObjectStopping}/{@code onObjectDestroying}
 *     не ветит и не пропускает {@code stopObject}/{@code destroyObject};
 *     <li>{@code onObjectStopped} — после фактической остановки: при сбое {@code stopObject} не вызывается,
 *     сбой уведомляется через {@code onObjectFailure};
 *     <li>{@code onObjectDestroyed} — после попытки уничтожения: вызывается всегда, включая случай сбоя
 *     {@code destroyObject} (failure-роутинга на пути destroy нет);
 *     <li>исключения не теряются: первое — primary, остальные — в {@link Throwable#getSuppressed()};
 *     <li>replace-ветка {@code put} на существующий ключ: старый объект полностью деинициализируется
 *     (stop → remove → destroy) до инициализации нового; replace нетранзакционен — при сбое нового
 *     объекта старый не восстанавливается. События журнала размечаются метками {@code (old)}/{@code (new)};
 *     <li>{@code null} из фабрики отсекается {@link java.util.Objects#requireNonNull} до хуков:
 *     NPE с ключом, хуки и адаптер null не видят, откатного destroy нет (аудит-находка CM-06).
 * </ul>
 * Менеджер — однопоточный {@link HashManager}, чтобы порядок событий в журнале был детерминирован.
 */
public class LifecycleHooksJournalTest {

    @Test
    public void lifecycle_happyPath_hooksAndAdapterCalledInOrder() throws Exception {
        final Journal journal = new Journal();
        final Manager<String, Object> manager = new HashManager<>(new RecordingAdapter(journal), new RecordingHooks(journal));
        manager.computeIfAbsent("Item1", () -> new Object());
        manager.remove("Item1");
        Assertions.assertArrayEquals(
                new String[]{"created", "starting", "start", "started", "stopping", "stop", "stopped", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void remove_destroyAdapterFails_onObjectDestroyedStillCalledOnce() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failDestroyObject = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, new RecordingHooks(journal));
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        Assertions.assertEquals("destroyObject failure.", thrown.getMessage());
        Assertions.assertEquals(0, thrown.getSuppressed().length);
        // Условие onObjectDestroyed снято: терминальный хук доходит и при сбое адаптера.
        Assertions.assertArrayEquals(new String[]{"stopping", "stop", "stopped", "destroying", "destroy", "destroyed"}, journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void remove_destroyAdapterAndDestroyedHookFail_firstPrimarySecondSuppressed() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failDestroyObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.failOnObjectDestroyed = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        Assertions.assertEquals("destroyObject failure.", thrown.getMessage());
        Assertions.assertArrayEquals(
                new String[]{"onObjectDestroyed failure."},
                Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).toArray(String[]::new));
        Assertions.assertArrayEquals(new String[]{"stopping", "stop", "stopped", "destroying", "destroy", "destroyed"}, journal.toArray());
    }

    @Test
    public void remove_stopAdapterFails_stoppedHookSkippedFailureHookCalled() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failStopObject = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, new RecordingHooks(journal));
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        Assertions.assertEquals("stopObject failure.", thrown.getMessage());
        Assertions.assertEquals(0, thrown.getSuppressed().length);
        // onObjectStopped — только по факту остановки; сбой уведомлён через onObjectFailure.
        // Уничтожение при этом выполняется безусловно (best-effort teardown в doDeinitializeEntry).
        Assertions.assertArrayEquals(
                new String[]{"stopping", "stop", "failure", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void remove_objectFailureHookFails_originalErrorPrimaryHookFailureSuppressed() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failStopObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.failOnObjectFailure = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        // Stop-путь: исходный сбой остаётся primary, ошибка failure-хука доставлена ей в suppressed
        // (в отличие от start-пути, где бросок хука становится primary).
        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        Assertions.assertEquals("stopObject failure.", thrown.getMessage());
        Assertions.assertArrayEquals(
                new String[]{"onObjectFailure failure."},
                Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).toArray(String[]::new));
        Assertions.assertArrayEquals(
                new String[]{"stopping", "stop", "failure", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void remove_objectFailureHookRethrowsGivenError_originalDeliveredWithoutSelfSuppression() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failStopObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.rethrowOnObjectFailure = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        // Хук вернул тот же экземпляр: self-suppression пропущена guard'ом, исходный сбой доставлен
        // без подмены на IllegalArgumentException('Self-suppression not permitted').
        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        Assertions.assertEquals("stopObject failure.", thrown.getMessage());
        Assertions.assertEquals(0, thrown.getSuppressed().length);
        Assertions.assertArrayEquals(
                new String[]{"stopping", "stop", "failure", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void remove_objectFailureHookThrowsVirtualMachineError_vmePrimaryStopFailureSuppressed() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failStopObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.vmErrorOnObjectFailure = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        // VME из failure-хука никогда не уходит в suppressed: выходит primary с прицепленной ошибкой
        // остановки — до редизайна так и шло (handler-исключение Try становилось primary).
        final OutOfMemoryError thrown = Assertions.assertThrows(OutOfMemoryError.class, () -> manager.remove("Item1"));
        Assertions.assertEquals("hook vm error.", thrown.getMessage());
        Assertions.assertArrayEquals(
                new String[]{"stopObject failure."},
                Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).toArray(String[]::new));
        Assertions.assertArrayEquals(
                new String[]{"stopping", "stop", "failure", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void clear_objectFailureHookThrowsVirtualMachineError_bulkLoopAborts() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failStopObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.vmErrorOnObjectFailure = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        manager.computeIfAbsent("Item1", () -> new Object());
        manager.computeIfAbsent("Item2", () -> new Object());
        journal.events.clear();

        // Политика doRemoveKeys: VirtualMachineError прерывает bulk-цикл — обработан ровно один ключ.
        Assertions.assertThrows(OutOfMemoryError.class, () -> manager.clear());
        Assertions.assertEquals(1, manager.size());
        Assertions.assertEquals(6, journal.events.size());
        Assertions.assertEquals(1, journal.events.stream().filter("failure"::equals).count());
    }

    @Test
    public void computeIfAbsent_entryAddedFailsAndRollbackVme_vmePrimaryErrorsSuppressed() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failStopObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.vmErrorOnObjectFailure = true;
        final Manager<String, Object> manager = new HashManager<String, Object>(adapter, hooks) {
            @Override
            protected void onEntryAdded(Entry<Object> entry) {
                journal.add("entryAdded");
                throw new IllegalStateException("entryAdded failure.");
            }
        };

        // VME из failure-хука не подавляется и на rollback-пути инициализации: он primary, ошибка
        // остановки и отказа регистрации едут при нём suppressed, освобождение ресурсов доходит до конца.
        final OutOfMemoryError thrown = Assertions.assertThrows(OutOfMemoryError.class,
                () -> manager.computeIfAbsent("Item1", () -> new Object()));
        Assertions.assertArrayEquals(
                new String[]{"stopObject failure.", "entryAdded failure."},
                Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).toArray(String[]::new));
        Assertions.assertArrayEquals(
                new String[]{"created", "starting", "start", "started", "entryAdded",
                        "stopping", "stop", "failure", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void computeIfAbsent_startedHookFailsAndRollbackVme_vmePropagatesAndCleanupCompletes() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failStopObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.failOnObjectStarted = true;
        hooks.vmErrorOnObjectFailure = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);

        // Тот же VME на rollback стартового сбоя: освобождение доходит до конца, уведомления приходят
        // оба — VME репортится в onObjectFailure как любой throwable, а бросок хука его не перекрывает.
        Assertions.assertThrows(OutOfMemoryError.class, () -> manager.computeIfAbsent("Item1", () -> new Object()));
        Assertions.assertTrue(manager.isEmpty());
        Assertions.assertEquals(2, journal.events.stream().filter("failure"::equals).count());
        Assertions.assertEquals(1, journal.events.stream().filter("destroyed"::equals).count());
    }

    @Test
    public void remove_objectFailureHookThrowsInterruptedException_goesToSuppressedWithoutFlagRestore() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failStopObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.interruptOnObjectFailure = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        // InterruptedException из хука уходит в suppressed наравне с прочими Exception. Флаг
        // прерывания менеджер не восстанавливает: это обязанность места, явно ловящего
        // InterruptedException (ср. SyncLockSource), а не generic catch (Exception).
        Thread.interrupted(); // consume any residual flag from previous tests on this thread
        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        Assertions.assertEquals("stopObject failure.", thrown.getMessage());
        Assertions.assertArrayEquals(
                new String[]{"hook interrupted."},
                Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).toArray(String[]::new));
        Assertions.assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    public void remove_abortClosing_keepsObjectSkipsDestroyReportsRefusalViaFailureHook() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final RecordingHooks hooks = new RecordingHooks(journal);
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        final Object item = manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();
        adapter.abortStopObject = true;

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.remove("Item1"));
        Assertions.assertEquals("stopObject aborted.", thrown.getMessage());
        // Отказ от закрытия — не сбой: onObjectStopped и destroy пропускаются, запись остаётся;
        // onObjectFailure уведомляется самим отказом (AbortClosingObjectException как throwable).
        Assertions.assertArrayEquals(new String[]{"stopping", "stop", "failure"}, journal.toArray());
        // На деинициализации хук получает сам wrapper отказа — формой onObjectFailure различает отказ и сбой.
        Assertions.assertEquals(1, hooks.failures.size());
        Assertions.assertTrue(hooks.failures.get(0) instanceof AbortClosingObjectException);
        Assertions.assertTrue(manager.containsKey("Item1"));
        Assertions.assertSame(item, manager.getIfPresent("Item1"));
        Assertions.assertEquals(1, manager.size());

        // Отказ не оставляет ключ в состоянии перехода: повторное удаление проходит штатно.
        adapter.abortStopObject = false;
        Assertions.assertSame(item, manager.remove("Item1"));
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void put_abortClosing_keepsOldObjectAndDoesNotCreateNew() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final Manager<String, Object> manager = new HashManager<>(adapter, new RecordingHooks(journal));
        final Object oldItem = manager.computeIfAbsent("Item1", () -> new Labeled("old"));
        journal.events.clear();
        adapter.abortStopObject = true;
        final AtomicInteger factoryCalls = new AtomicInteger();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.put("Item1", () -> {
                    factoryCalls.incrementAndGet();
                    return new Labeled("new");
                }));
        Assertions.assertEquals("stopObject aborted.", thrown.getMessage());
        // Старый объект остался в менеджере, деинициализация отменена, новый объект не создавался.
        Assertions.assertArrayEquals(new String[]{"stopping(old)", "stop(old)", "failure(old)"}, journal.toArray());
        Assertions.assertEquals(0, factoryCalls.get());
        Assertions.assertEquals(1, manager.size());
        Assertions.assertSame(oldItem, manager.get("Item1"));
    }

    @Test
    public void computeIfAbsent_entryAddedFails_stopAbortedOnRollback_originalErrorWinsAndEntryDestroyed() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final Manager<String, Object> manager = new HashManager<String, Object>(adapter, new RecordingHooks(journal)) {
            @Override
            protected void onEntryAdded(Entry<Object> entry) {
                journal.add("entryAdded");
                throw new IllegalStateException("entryAdded failure.");
            }
        };
        adapter.abortStopObject = true;

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.computeIfAbsent("Item1", () -> new Object()));
        Assertions.assertEquals("entryAdded failure.", thrown.getMessage());
        // На rollback отменять нечего: отказ развёрнут в причину, доставлен через onObjectFailure и ушёл
        // в suppressed исходной ошибки; неопубликованная запись уничтожена и отсутствует в менеджере.
        Assertions.assertEquals(1, thrown.getSuppressed().length);
        Assertions.assertEquals("stopObject aborted.", thrown.getSuppressed()[0].getMessage());
        Assertions.assertArrayEquals(
                new String[]{"created", "starting", "start", "started", "entryAdded",
                        "stopping", "stop", "failure", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void computeIfAbsent_startedHookFails_stopAbortedOnRollback_originalErrorWinsAndEntryDestroyed() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.failOnObjectStarted = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        adapter.abortStopObject = true;

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.computeIfAbsent("Item1", () -> new Object()));
        Assertions.assertEquals("onObjectStarted failure.", thrown.getMessage());
        // Оба сбоя доставлены через onObjectFailure: развёрнутый отказ rollback-остановки и исходный.
        Assertions.assertEquals(1, thrown.getSuppressed().length);
        Assertions.assertEquals("stopObject aborted.", thrown.getSuppressed()[0].getMessage());
        Assertions.assertEquals(2, hooks.failures.size());
        // На rollback хук видит развёрнутую причину отказа, а не wrapper AbortClosingObjectException.
        Assertions.assertFalse(hooks.failures.get(0) instanceof AbortClosingObjectException);
        Assertions.assertEquals("stopObject aborted.", hooks.failures.get(0).getMessage());
        Assertions.assertEquals("onObjectStarted failure.", hooks.failures.get(1).getMessage());
        Assertions.assertArrayEquals(
                new String[]{"created", "starting", "start", "started",
                        "stopping", "stop",  "failure", "failure",
                        "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void remove_stoppingHookFails_stopAndDestroyedNotVetoed() throws Exception {
        final Journal journal = new Journal();
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.failOnObjectStopping = true;
        final Manager<String, Object> manager = new HashManager<>(new RecordingAdapter(journal), hooks);
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        Assertions.assertEquals("onObjectStopping failure.", thrown.getMessage());
        Assertions.assertEquals(0, thrown.getSuppressed().length);
        // Before-хук не ветит освобождение: stop прошёл, stopped отрапортован, сбой хука доставлен через onObjectFailure.
        Assertions.assertArrayEquals(
                new String[]{"stopping", "stop", "stopped", "failure", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void remove_stoppingHookAndStopObjectFail_stopErrorPrimaryStoppingFailureSuppressed() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.failStopObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.failOnObjectStopping = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        // Сбой адаптера — primary; ошибка onObjectStopping не теряется: доставлена вызывающему как
        // suppressed (в том же виде её получает onObjectFailure).
        Assertions.assertEquals("stopObject failure.", thrown.getMessage());
        Assertions.assertArrayEquals(
                new String[]{"onObjectStopping failure."},
                Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).toArray(String[]::new));
        Assertions.assertArrayEquals(
                new String[]{"stopping", "stop",  "failure", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void remove_stoppingHookFailsAndStopRefused_refusalCauseCarriesStoppingFailureEntryKept() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        adapter.abortStopObject = true;
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.failOnObjectStopping = true;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        final Object item = manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        // Отказ развёрнут в причину; собранные ошибки фазы остановки дошли до вызывающего как suppressed.
        Assertions.assertEquals("stopObject aborted.", thrown.getMessage());
        Assertions.assertArrayEquals(
                new String[]{"onObjectStopping failure."},
                Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).toArray(String[]::new));
        Assertions.assertArrayEquals(new String[]{"stopping", "stop", "failure"}, journal.toArray());
        Assertions.assertSame(item, manager.getIfPresent("Item1"));
        Assertions.assertEquals(1, manager.size());
    }

    @Test
    public void remove_stoppingErrorSharedAsRefusalCause_causeDeliveredWithoutSelfSuppression() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final RecordingHooks hooks = new RecordingHooks(journal);
        final IllegalStateException stoppingError = new IllegalStateException("onObjectStopping failure.");
        hooks.stoppingError = stoppingError;
        adapter.abortStopObject = true;
        adapter.refusalCause = stoppingError;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);
        final Object item = manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        // Отказ, причиной которого является тот же экземпляр, что бросил остановочный хук:
        // перенос suppressed на причину пропускает self-инстанс — причина доставлена без IAE, запись цела.
        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, () -> manager.remove("Item1"));
        Assertions.assertSame(stoppingError, thrown);
        Assertions.assertEquals(0, thrown.getSuppressed().length);
        Assertions.assertArrayEquals(new String[]{"stopping", "stop", "failure"}, journal.toArray());
        Assertions.assertSame(item, manager.getIfPresent("Item1"));
        Assertions.assertEquals(1, manager.size());
    }

    @Test
    public void computeIfAbsent_startedHookFailsAndRollbackRefusalSharesStoppingError_errorsAggregatedOnStartFailure() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.failOnObjectStarted = true;
        final IllegalStateException stoppingError = new IllegalStateException("onObjectStopping failure.");
        hooks.stoppingError = stoppingError;
        adapter.abortStopObject = true;
        adapter.refusalCause = stoppingError;
        final Manager<String, Object> manager = new HashManager<>(adapter, hooks);

        // Тот же общий экземпляр на не-отменяемом rollback-пути: развёртка пропускает self-suppression,
        // ошибка хука старта остаётся primary, ошибка остановки доставлена ей в suppressed.
        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.computeIfAbsent("Item1", () -> new Object()));
        Assertions.assertEquals("onObjectStarted failure.", thrown.getMessage());
        Assertions.assertArrayEquals(
                new String[]{"onObjectStopping failure."},
                Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).toArray(String[]::new));
        Assertions.assertArrayEquals(
                new String[]{"created", "starting", "start", "started",
                        "stopping", "stop",  "failure", "failure",
                        "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void remove_entryRemovingThrows_removalNotCancelledAndErrorPropagates() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final Manager<String, Object> manager = new HashManager<String, Object>(adapter, new RecordingHooks(journal)) {
            @Override
            protected void onEntryRemoving(Entry<Object> entry) {
                journal.add("entryRemoving");
                throw new IllegalStateException("entryRemoving failure.");
            }
        };
        manager.computeIfAbsent("Item1", () -> new Object());
        journal.events.clear();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.remove("Item1"));
        Assertions.assertEquals("entryRemoving failure.", thrown.getMessage());
        // onEntryRemoving уведомительный: бросок не ветит удаление — stop/destroy доходят до конца, запись удалена.
        Assertions.assertArrayEquals(
                new String[]{"stopping", "stop", "stopped", "entryRemoving", "destroying", "destroy", "destroyed"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void computeIfAbsent_createdHookFails_objectRolledBackDestroyedAndNoFailureHook() throws Exception {
        final Journal journal = new Journal();
        final RecordingHooks hooks = new RecordingHooks(journal);
        hooks.failOnObjectCreated = true;
        final Manager<String, Object> manager = new HashManager<>(new RecordingAdapter(journal), hooks);

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.computeIfAbsent("Item1", () -> new Object()));
        Assertions.assertEquals("onObjectCreated failure.", thrown.getMessage());
        // Откат уничтожает непубликованный объект; на пути destroy failure-хука нет — журнал без "failure".
        Assertions.assertArrayEquals(new String[]{"created", "destroying", "destroy", "destroyed"}, journal.toArray());
        Assertions.assertFalse(manager.containsKey("Item1"));
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void put_existingKey_oldObjectFullyDeinitializedBeforeNewObjectInitialized() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        // Entry-колбэки трейсятся переопределением onEntryRemoving/onEntryAdded: onEntryRemoving — после stop
        // старого и до удаления записи, onEntryAdded — после start нового (контракт из Javadoc
        // onEntryAdded/onEntryRemoving).
        final Manager<String, Object> manager = new HashManager<String, Object>(adapter, new RecordingHooks(journal)) {
            @Override
            protected void onEntryRemoving(Entry<Object> entry) {
                journal.add("entryRemoving");
            }

            @Override
            protected void onEntryAdded(Entry<Object> entry) {
                journal.add("entryAdded");
            }
        };
        final Object oldItem = manager.computeIfAbsent("Item1", () -> new Labeled("old"));
        journal.events.clear();
        final AtomicReference<Object> newItem = new AtomicReference<>();

        final Object returned = manager.put("Item1", () -> {
            final Labeled item = new Labeled("new");
            newItem.set(item);
            return item;
        });

        // Контракт возврата как у Map#put: предыдущий экземпляр; новый доступен по ключу.
        Assertions.assertSame(oldItem, returned);
        Assertions.assertSame(newItem.get(), manager.get("Item1"));
        Assertions.assertEquals(1, manager.size());
        Assertions.assertArrayEquals(
                new String[]{
                        "stopping(old)", "stop(old)", "stopped(old)", "entryRemoving", "destroying(old)", "destroy(old)", "destroyed(old)",
                        "created(new)", "starting(new)", "start(new)", "started(new)", "entryAdded"},
                journal.toArray());
    }

    @Test
    public void put_oldObjectStopFails_failureHookForOldNewObjectNotCreated() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final Manager<String, Object> manager = new HashManager<>(adapter, new RecordingHooks(journal));
        manager.computeIfAbsent("Item1", () -> new Labeled("old"));
        journal.events.clear();
        adapter.failStopObject = true;
        final AtomicInteger factoryCalls = new AtomicInteger();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.put("Item1", () -> {
                    factoryCalls.incrementAndGet();
                    return new Labeled("new");
                }));
        Assertions.assertEquals("stopObject failure.", thrown.getMessage());
        Assertions.assertEquals(0, thrown.getSuppressed().length);
        // Деинициализация старого объекта — как на пути remove: stopped пропущен, сбой через onObjectFailure(old),
        // уничтожение безусловно. Новый объект не создаётся: doInitializeEntry не доходит до factory.
        Assertions.assertArrayEquals(
                new String[]{"stopping(old)", "stop(old)", "failure(old)", "destroying(old)", "destroy(old)", "destroyed(old)"},
                journal.toArray());
        Assertions.assertEquals(0, factoryCalls.get());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void put_oldObjectDestroyFails_destroyedHookStillCalledNewObjectNotCreated() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final Manager<String, Object> manager = new HashManager<>(adapter, new RecordingHooks(journal));
        manager.computeIfAbsent("Item1", () -> new Labeled("old"));
        journal.events.clear();
        adapter.failDestroyObject = true;
        final AtomicInteger factoryCalls = new AtomicInteger();

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.put("Item1", () -> {
                    factoryCalls.incrementAndGet();
                    return new Labeled("new");
                }));
        Assertions.assertEquals("destroyObject failure.", thrown.getMessage());
        Assertions.assertEquals(0, thrown.getSuppressed().length);
        // Сбой destroy в doDeinitializeEntry — primary (остановка прошла успешно), терминальный хук доходит.
        Assertions.assertArrayEquals(
                new String[]{"stopping(old)", "stop(old)", "stopped(old)", "destroying(old)", "destroy(old)", "destroyed(old)"},
                journal.toArray());
        Assertions.assertEquals(0, factoryCalls.get());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void put_newObjectStartFails_oldObjectAlreadyDestroyedAndNotRestored() throws Exception {
        final Journal journal = new Journal();
        final RecordingAdapter adapter = new RecordingAdapter(journal);
        final Manager<String, Object> manager = new HashManager<>(adapter, new RecordingHooks(journal));
        manager.computeIfAbsent("Item1", () -> new Labeled("old"));
        journal.events.clear();
        adapter.failStartObject = true;

        final IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class,
                () -> manager.put("Item1", () -> new Labeled("new")));
        Assertions.assertEquals("startObject failure.", thrown.getMessage());
        Assertions.assertEquals(0, thrown.getSuppressed().length);
        // Replace нетранзакционен: старый объект уничтожен до старта нового и не восстанавливается при
        // откате нового (rollback doInitializeEntry: remove + destroy, failure-хук — у стартового сбоя).
        Assertions.assertArrayEquals(
                new String[]{
                        "stopping(old)", "stop(old)", "stopped(old)", "destroying(old)", "destroy(old)", "destroyed(old)",
                        "created(new)", "starting(new)", "start(new)", "failure(new)",
                        "destroying(new)", "destroy(new)", "destroyed(new)"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void computeIfAbsent_factoryReturnsNull_npeWithKeyAndHooksNotCalled() throws Exception {
        final Journal journal = new Journal();
        final Manager<String, Object> manager = new HashManager<>(new RecordingAdapter(journal), new RecordingHooks(journal));

        final NullPointerException thrown = Assertions.assertThrows(NullPointerException.class,
                () -> manager.computeIfAbsent("Item1", () -> null));
        Assertions.assertEquals("The object factory for key 'Item1' returned null.", thrown.getMessage());
        // null отсекается до onObjectCreated: ни creation-хуков, ни откатного destroy (мы вне rollback-Try).
        Assertions.assertEquals(0, journal.events.size());
        Assertions.assertTrue(manager.isEmpty());
    }

    @Test
    public void put_factoryReturnsNull_previousDeinitializedAndNullNotPassedToHooks() throws Exception {
        final Journal journal = new Journal();
        final Manager<String, Object> manager = new HashManager<>(new RecordingAdapter(journal), new RecordingHooks(journal));
        manager.computeIfAbsent("Item1", () -> new Labeled("old"));
        journal.events.clear();

        final NullPointerException thrown = Assertions.assertThrows(NullPointerException.class,
                () -> manager.put("Item1", () -> null));
        Assertions.assertEquals("The object factory for key 'Item1' returned null.", thrown.getMessage());
        // Replace нетранзакционен (CM-04): старый деинициализирован до вызова фабрики; null к хукам не дошёл.
        Assertions.assertArrayEquals(
                new String[]{"stopping(old)", "stop(old)", "stopped(old)", "destroying(old)", "destroy(old)", "destroyed(old)"},
                journal.toArray());
        Assertions.assertTrue(manager.isEmpty());
    }

    /**
     * Объект с меткой: позволяет различить в журнале события старого и нового объектов replace-ветки.
     */
    private static final class Labeled {
        private final String label;

        private Labeled(String label) {
            this.label = label;
        }
    }

    /**
     * Имя события с меткой объекта: {@code event(label)} для {@link Labeled}, иначе просто {@code event}.
     */
    private static String event(String event, Object object) {
        return object instanceof Labeled ? event + "(" + ((Labeled) object).label + ")" : event;
    }

    /**
     * Журнал событий: имя события добавляется до броска настроенного исключения, чтобы событие
     * присутствовало в журнале даже в отказной ветке.
     */
    private static final class Journal {
        private final List<String> events = new ArrayList<>();

        private void add(String event) {
            events.add(event);
        }

        private String[] toArray() {
            return events.toArray(new String[0]);
        }
    }

    private static final class RecordingAdapter implements ManagedAdapter<Object> {
        private final Journal journal;
        private boolean failStartObject;
        private boolean failStopObject;
        private boolean abortStopObject;
        private boolean failDestroyObject;
        private Throwable refusalCause;

        private RecordingAdapter(Journal journal) {
            this.journal = journal;
        }

        @Override
        public void startObject(Object object) throws Exception {
            journal.add(event("start", object));
            if (failStartObject) {
                throw new IllegalStateException("startObject failure.");
            }
        }

        @Override
        public void stopObject(Object object) throws Exception {
            journal.add(event("stop", object));
            if (abortStopObject) {
                throw new AbortClosingObjectException(
                        refusalCause != null ? refusalCause : new IllegalStateException("stopObject aborted."));
            }
            if (failStopObject) {
                throw new IllegalStateException("stopObject failure.");
            }
        }

        @Override
        public void destroyObject(Object object) throws Exception {
            journal.add(event("destroy", object));
            if (failDestroyObject) {
                throw new IllegalStateException("destroyObject failure.");
            }
        }
    }

    private static final class RecordingHooks implements Manager.Hooks<String, Object> {
        private final Journal journal;
        private boolean failOnObjectCreated;
        private boolean failOnObjectStopping;
        private boolean failOnObjectStarted;
        private boolean failOnObjectDestroyed;
        private boolean failOnObjectFailure;
        private boolean rethrowOnObjectFailure;
        private boolean vmErrorOnObjectFailure;
        private boolean interruptOnObjectFailure;
        private RuntimeException stoppingError;
        private final List<Throwable> failures = new ArrayList<>();

        private RecordingHooks(Journal journal) {
            this.journal = journal;
        }

        @Override
        public void onObjectCreated(String key, Object object) throws Exception {
            journal.add(event("created", object));
            if (failOnObjectCreated) {
                throw new IllegalStateException("onObjectCreated failure.");
            }
        }

        @Override
        public void onObjectStarting(Object object) throws Exception {
            journal.add(event("starting", object));
        }

        @Override
        public void onObjectStarted(Object object) throws Exception {
            journal.add(event("started", object));
            if (failOnObjectStarted) {
                throw new IllegalStateException("onObjectStarted failure.");
            }
        }

        @Override
        public void onObjectFailure(Object object, Throwable throwable) throws Exception {
            journal.add(event("failure", object));
            failures.add(throwable);
            if (rethrowOnObjectFailure) {
                // Propagate-форма: тот же экземпляр возвращается менеджеру (asUnchecked сохраняет инстанс).
                throw ExceptionUtils.asUnchecked(throwable);
            }
            if (failOnObjectFailure) {
                throw new IllegalStateException("onObjectFailure failure.");
            }
            if (vmErrorOnObjectFailure) {
                throw new OutOfMemoryError("hook vm error.");
            }
            if (interruptOnObjectFailure) {
                throw new InterruptedException("hook interrupted.");
            }
        }

        @Override
        public void onObjectStopping(Object object) throws Exception {
            journal.add(event("stopping", object));
            if (stoppingError != null) {
                throw stoppingError;
            }
            if (failOnObjectStopping) {
                throw new IllegalStateException("onObjectStopping failure.");
            }
        }

        @Override
        public void onObjectStopped(Object object) throws Exception {
            journal.add(event("stopped", object));
        }

        @Override
        public void onObjectDestroying(Object object) throws Exception {
            journal.add(event("destroying", object));
        }

        @Override
        public void onObjectDestroyed(Object object) throws Exception {
            journal.add(event("destroyed", object));
            if (failOnObjectDestroyed) {
                throw new IllegalStateException("onObjectDestroyed failure.");
            }
        }
    }

}
