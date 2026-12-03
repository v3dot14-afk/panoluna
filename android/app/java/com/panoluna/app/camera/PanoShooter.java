package com.panoluna.app.camera;

import android.os.Handler;
import android.os.Looper;

import com.panoluna.app.data.Settings;
import com.panoluna.app.proto.ProtoCodes;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Съёмка плана из 27 отдельных фотографий: 26 кадров сетки и отдельная цель зенита.
 * Снимки сохраняются на камере и при необходимости сшиваются пользователем отдельно.
 * Встроенный режим панорамы камеры здесь не вызывается.
 *
 * - **Режим фото**: обычный одиночный кадр PHOTO_SINGLE (0).
 * - **Параметры изображения** можно отдельно прочитать/изменить в настройках камеры;
 *   сам планировщик не переключает их и использует текущие настройки камеры.
 * - **Поворот гимбала**: каждая точка задаётся абсолютными Pan/Pitch, отправляется одним
 *   SET_ANGLE и подтверждается последовательными GET_ANGLE до съёмки.
 *
 * Порядок важен: TAKE_PICTURE отвечает, когда камера **приняла** кадр, а не когда записала
 * файл. Перед движением к следующей точке и новым TAKE_PICTURE планировщик ждёт
 * подтверждения idle, поэтому кадры не пересекаются, а движение не начинается во время
 * неизвестной фазы экспозиции/записи. Снимки сохраняются **на камеру**.
 *
 * Пауза/стоп кооперативны: они не перебивают команду посредине, а завершают захват в
 * безопасный момент (между кадрами, при неподвижном гимбале).
 */
public final class PanoShooter {

    public enum State {
        IDLE, RUNNING, PAUSED, DONE, STOPPED, ERROR
    }

    public interface Listener {
        void onStateChanged(State state);

        void onProgress(int done, int total);

        void onShot(int index, String uri, float pan, float tilt);

        void onError(String message);

        void onLog(String message);
    }

    private final Settings settings;
    private final CameraClient camera;
    private final Gimbal gimbal;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private final AtomicBoolean pauseRequested = new AtomicBoolean(false);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);

    private volatile State state = State.IDLE;
    private volatile Listener listener;
    private volatile PanoPlan plan;
    private volatile int cursor;
    private volatile String lastError;

    public PanoShooter(Settings settings, CameraClient camera, Gimbal gimbal) {
        this.settings = settings;
        this.camera = camera;
        this.gimbal = gimbal;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public State getState() {
        return state;
    }

    public PanoPlan getPlan() {
        return plan;
    }

    public int getCursor() {
        return cursor;
    }

    public String getLastError() {
        return lastError;
    }

    public boolean isBusy() {
        State s = state;
        return s == State.RUNNING || s == State.PAUSED;
    }

    /** Гимбал: нужен экранному логу для отладочных строк об абсолютных углах. */
    public Gimbal gimbal() {
        return gimbal;
    }

    public void start(final PanoPlan plan) {
        if (isBusy()) {
            return;
        }
        this.plan = plan;
        this.cursor = 0;
        this.shotsDone = 0;
        this.positioned = false;
        this.lastError = null;
        pauseRequested.set(false);
        stopRequested.set(false);
        setState(State.RUNNING);
        log("Панорама из " + plan.size() + " кадров: ряды 6/7/7/6 плюс зенит");
        log(String.format(java.util.Locale.US,
                "Абсолютные SET_ANGLE + подтверждение GET_ANGLE; Pan %.2f…%.2f°, "
                        + "Pitch %.2f/%.2f/%.2f/%.2f°, зенит %.2f° (отступ ≥1,5° от пределов); "
                        + "надирный пробел ≈%.2f°",
                plan.getPanMin(), plan.getPanMax(), plan.getRowPitch(0), plan.getRowPitch(1),
                plan.getRowPitch(2), plan.getRowPitch(3), plan.getZenithPitch(),
                plan.getNadirGapDegrees()));
        worker.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    runPlan();
                } catch (Throwable t) {
                    // Сбой в рабочем потоке НИКОГДА не должен быть молчаливым: иначе
                    // панорама просто замирает без единой строки в логе (так и было в
                    // v1.16.11 — лог обрывался на первой точке).
                    lastError = String.valueOf(t);
                    setState(State.ERROR);
                    publishError("Сбой планировщика: " + t);
                    log("СБОЙ ПЛАНИРОВЩИКА: " + t);
                }
            }
        });
    }

    /**
     * Пауза запрашивается кооперативно: уже отправленный SET_ANGLE доезжает до цели и
     * подтверждается GET_ANGLE, после чего поток останавливается перед следующим кадром.
     * Прерывать движение вектором STOP нельзя — тогда поза осталась бы непроверенной.
     */
    public void pause() {
        if (state == State.RUNNING) {
            pauseRequested.set(true);
            setState(State.PAUSED);
            log("Пауза запрошена; текущий SET_ANGLE доедет до цели, затем серия остановится");
        }
    }

    /** Продолжение с того места, где остановились. */
    public void resume() {
        if (state != State.PAUSED) {
            return;
        }
        pauseRequested.set(false);
        setState(State.RUNNING);
        log("Продолжение");
        worker.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    runPlan();
                } catch (Throwable t) {
                    // Сбой в рабочем потоке НИКОГДА не должен быть молчаливым: иначе
                    // панорама просто замирает без единой строки в логе (так и было в
                    // v1.16.11 — лог обрывался на первой точке).
                    lastError = String.valueOf(t);
                    setState(State.ERROR);
                    publishError("Сбой планировщика: " + t);
                    log("СБОЙ ПЛАНИРОВЩИКА: " + t);
                }
            }
        });
    }

    /** Стоп: останавливает гимбал и оставляет уже сделанные кадры на камере. */
    public void stop() {
        stopRequested.set(true);
        pauseRequested.set(false);
        gimbal.stop(camera);
        if (state == State.RUNNING || state == State.PAUSED) {
            setState(State.STOPPED);
            log("Стоп");
        }
    }

    private void runPlan() {
        List<PanoPlan.Shot> shots = plan.shots();
        if (cursor == 0) {
            // Защищаем и первый кадр нового запуска: камера могла ещё записывать последний
            // кадр предыдущей панорамы. Сначала подтверждаем idle, только потом трогаем гимбал.
            log("Проверяю готовность камеры перед первым движением");
            if (!awaitCameraReady(shots.size())) {
                if (stopRequested.get()) {
                    setState(State.STOPPED);
                    return;
                }
                setState(State.ERROR);
                publishError("Камера не подтвердила готовность перед началом панорамы");
                return;
            }
            if (stopRequested.get()) {
                setState(State.STOPPED);
                return;
            }
            if (pauseRequested.get()) {
                setState(State.PAUSED);
                return;
            }
        }
        // Только обычный одиночный кадр; встроенная панорама камеры не запускается.
        if (!enterSingleMode()) {
            log("Не удалось подтвердить режим фото: съёмка продолжается");
        } else {
            log("Режим фото активирован");
        }
        // ФОКУС. Режим AF-S поставить нельзя: числа к именам AF_LENS_INFO /
        // AUTO_FOCUS_MODE в прошивке зашифрованы (AppShield), а перебор вслепую
        // вредит — проверено на аппарате: на любой номер камера отвечает 200, и
        // «успех» на 128 типах означает, что ответ пустой, а не что режим применён.
        // Поэтому фокус оставлен камере, а кадры снимаются с паузой на успокоение
        // гимбала: за 2.5 минуты съёмки AF-C успевает перестроиться между кадрами
        // по-разному. Практический выход — снимать сцену без близких предметов в
        // кадре либо снимать в ручном фокусе, если он включается на самой камере.
        // Скорость гимбала — photography option 0x55 (Ripwords PROTOCOL-GAP.md). Без явной
        // записи камера остаётся с нулевой/неизвестной скоростью, и векторные команды
        // игнорируются. Полезная нагрузка побайтово совпадает с эталоном 08551205aa050210031806.
        log("Устанавливаю скорость гимбала (уровень 3)");
        camera.setGimbalSpeed(3, new CameraClient.Callback<Boolean>() {
            @Override
            public void onResult(Boolean value) {
                log("Скорость гимбала установлена");
            }

            @Override
            public void onError(String message) {
                log("Скорость гимбала не установлена: " + message);
            }
        });
        sleep(400L);
        // Смена режима фото может ронять стрим: оригинал вызывает ensureRunningForCapture()
        // после установки режима. Переустанавливаем стрим перед первым движением.
        log("Проверяю live-stream перед движением");
        camera.announceLiveView();
        // Даём камере время на запуск потока: один ответ START не означает, что кадры уже
        // поступают. Отдельная проверка первого видеокадра проверяется на экране предпросмотра.
        log("Ожидание прогрева live-stream перед движением");
        sleep(1500L);
        // БЕЗОПАСНАЯ СТАРТОВАЯ ПОЗА.
        // План больше не отсчитывается от нуля: каждая точка — абсолютный угол SET_ANGLE,
        // поэтому поза после прошлой съёмки не влияет на геометрию. BACK_CENTER оставлен как
        // предсказуемое исходное положение (гимбал не висит у предела) и как первая проверка
        // канала обратной связи: сразу читаем GET_ANGLE и пишем фактические yaw/pitch в лог.
        log("Возвращаю гимбал в центр перед первым абсолютным углом");
        camera.gimbalAction(ProtoCodes.GimbalAction.BACK_CENTER,
                new CameraClient.Callback<Boolean>() {
                    @Override
                    public void onResult(Boolean value) {
                        log("Команда центрирования принята");
                    }

                    @Override
                    public void onError(String message) {
                        log("Центрирование не подтверждено: " + message);
                    }
                });
        sleep(3500L);
        try {
            CameraClient.GimbalAngle start = camera.fetchGimbalAngleBlocking(1800L);
            if (start.yaw == null || start.pitch == null || start.grf == null) {
                log("Стартовый GET_ANGLE неполный: продолжаю, первая точка сама проверит датчик");
            } else {
                log(String.format(java.util.Locale.US,
                        "Стартовая поза: yaw %.2f° pitch %.2f° grf=%d (Pan %.2f°)",
                        start.yaw, start.pitch, start.grf,
                        GimbalRangePlan.panFromYaw(start.yaw)));
                gimbal.resetPosition(start.yaw, start.pitch);
            }
        } catch (Exception readError) {
            log("Стартовый GET_ANGLE не прочитан: " + readError);
        }
        while (cursor < shots.size()) {
            if (stopRequested.get()) {
                setState(State.STOPPED);
                return;
            }
            if (pauseRequested.get()) {
                setState(State.PAUSED);
                return;
            }
            // Проверяем живость сессии перед каждым кадром: на мёртвом сокете гимбал
            // не двигается, снимок не проходит, и раньше мы молча «проходили» все
            // оставшиеся точки, рапортуя успех. Лучше честно остановиться.
            if (!camera.isConnected()) {
                // Камера рвёт TCP во время съёмки (известное поведение Luna — в Ripwords
                // для этого есть auto-reconnect с backoff). Пробуем восстановить сессию
                // и ПРОДОЛЖИТЬ с той же точки, а не терять уже снятые кадры.
                log("Соединение потеряно на кадре " + (cursor + 1) + ": переподключаюсь");
                boolean back = reconnect(shots.size());
                if (!back) {
                    setState(State.ERROR);
                    publishError("Соединение с камерой потеряно на кадре " + (cursor + 1)
                            + " из " + shots.size() + ". Сделано: " + cursor + ".");
                    log("ОСТАНОВ: восстановить соединение не удалось, сделано " + cursor);
                    return;
                }
                log("Соединение восстановлено, продолжаю с кадра " + (cursor + 1));
            }
            final PanoPlan.Shot shot = shots.get(cursor);
            // Проверки паузы и стопа ОБЯЗАТЕЛЬНЫ до снимка и НЕ зависят от positioned:
            // иначе нажатие «Стоп» сразу после кадра делало бы ещё один снимок (при
            // positioned=true этот блок пропускался). Перед каждым снимком, кроме первого,
            // предыдущий проход уже подтвердил idle камеры.
            if (stopRequested.get()) {
                setState(State.STOPPED);
                return;
            }
            if (pauseRequested.get()) {
                setState(State.PAUSED);
                return;
            }
            // Обычно гимбал уже на месте: предыдущий проход переместил его к этой точке
            // после того, как камера подтвердила завершение предыдущего захвата.
            if (!positioned) {
                boolean reached = moveTo(shot);
                if (!reached) {
                    setState(State.ERROR);
                    publishError("Кадр " + (cursor + 1) + " не снят: фактический угол "
                            + "не достиг точки " + shot.label());
                    return;
                }
                if (stopRequested.get()) {
                    setState(State.STOPPED);
                    return;
                }
                if (pauseRequested.get()) {
                    setState(State.PAUSED);
                    return;
                }
            }
            positioned = false;
            boolean captured = shoot(shot);
            if (!captured) {
                // Кадр не снят обеими попытками: не выдаём его за снятый. Раньше
                // cursor++ шёл всегда, и итог сообщал полный план, хотя последний
                // кадр был отклонён камерой.
                setState(State.ERROR);
                publishError("Кадр " + (cursor + 1) + " не снят"
                        + (lastError == null ? " после двух попыток" : ": " + lastError));
                return;
            }
            shotsDone++;
            cursor++;
            publishProgress(cursor, shots.size());

            if (cursor < shots.size()) {
                // До любого движения и следующего кадра камера должна подтвердить, что
                // текущий захват закончен. Отдельного сигнала «экспозиция завершена, запись
                // ещё идёт» протокол не даёт — не двигаем гимбал во время неизвестной фазы.
                if (!awaitCameraReady(shots.size())) {
                    if (stopRequested.get()) {
                        setState(State.STOPPED);
                        return;
                    }
                    setState(State.ERROR);
                    publishError("Остановлено после кадра " + cursor
                            + ": камера не подтвердила готовность перед кадром "
                            + (cursor + 1));
                    return;
                }
                if (stopRequested.get()) {
                    setState(State.STOPPED);
                    return;
                }
                if (pauseRequested.get()) {
                    setState(State.PAUSED);
                    return;
                }

                PanoPlan.Shot next = shots.get(cursor);
                positioned = moveTo(next);
                if (!positioned) {
                    // «Стоп» сам гасит гимбал, поэтому неподтверждённый угол в этот момент —
                    // ожидаемое следствие команды пользователя, а не сбой съёмки.
                    if (stopRequested.get()) {
                        setState(State.STOPPED);
                        return;
                    }
                    if (pauseRequested.get()) {
                        setState(State.PAUSED);
                        return;
                    }
                    setState(State.ERROR);
                    publishError("Остановлено до кадра " + (cursor + 1)
                            + ": GET_ANGLE не подтвердил точку " + next.label());
                    return;
                }
            } else {
                awaitWriteTail();
            }
        }
        if (stopRequested.get()) {
            setState(State.STOPPED);
        } else if (pauseRequested.get()) {
            setState(State.PAUSED);
        } else {
            setState(State.DONE);
            log("Панорама завершена: " + shotsDone + " из " + shots.size() + " кадров на камере");
        }
    }

    /**
     * Восстанавливает сессию после обрыва: несколько попыток с нарастающей паузой
     * (как автоматическое переподключение в Ripwords). После успеха заново объявляет прямой эфир —
     * гимбал не станет двигаться на голом соединении после переподключения.
     *
     * @return true, если соединение поднято
     */
    private boolean reconnect(int total) {
        for (int attempt = 1; attempt <= 4; attempt++) {
            if (stopRequested.get()) {
                return false;
            }
            log("Переподключение, попытка " + attempt + " из 4");
            try {
                if (camera.reconnect()) {
                    sleep(800L);
                    camera.announceLiveView();
                    sleep(2500L);
                    return true;
                }
            } catch (Throwable t) {
                log("Попытка " + attempt + " не удалась: " + t);
            }
            sleep(1000L * attempt);
        }
        return false;
    }

    /**
     * Подтверждает idle камеры; если управляющий сокет оборвался, восстанавливает его и
     * повторно читает статус. После любого отказа движение и следующий кадр запрещены.
     */
    private boolean awaitCameraReady(int total) {
        if (!camera.isConnected()) {
            log("Соединение потеряно перед проверкой готовности: переподключаюсь");
            if (!reconnect(total)) {
                return false;
            }
        }
        if (awaitWrite()) {
            return true;
        }
        if (stopRequested.get() || camera.isConnected()) {
            return false;
        }
        log("Соединение потеряно при проверке статуса: переподключаюсь и проверяю снова");
        return reconnect(total) && awaitWrite();
    }

    private boolean moveTo(final PanoPlan.Shot shot) {
        float targetYaw = GimbalRangePlan.yawFromPan(shot.pan);
        log(String.format(java.util.Locale.US,
                "Точка %s: абсолютный Pan %.2f° (yaw SET_ANGLE %.2f°), pitch %.2f°%s",
                shot.label(), shot.pan, targetYaw, shot.tilt,
                shot.zenith ? " — зенит" : ""));
        final Object lock = new Object();
        final boolean[] reached = new boolean[1];
        final boolean[] completed = new boolean[1];
        // Не отправляем 118 непосредственно перед каждой точкой: объявление делается при
        // запуске/восстановлении потока, а отдельный эффект команды на активном стриме не
        // подтверждён автоматизированным тестом. См. docs/PROTOCOL.md.
        // Одно абсолютное SET_ANGLE, затем последовательные опросы GET_ANGLE до подтверждения.
        final long moveStart = System.currentTimeMillis();
        Thread mover = new Thread(new Runnable() {
            @Override
            public void run() {
                Gimbal.Callback done = new Gimbal.Callback() {
                    @Override
                    public void onDone(boolean value) {
                        synchronized (lock) {
                            reached[0] = value;
                            completed[0] = true;
                            lock.notifyAll();
                        }
                    }
                };
                gimbal.driveToAngleMeasured(shot.pan, shot.tilt,
                        30_000L, camera, done);
            }
        }, "pano-move");
        synchronized (lock) {
            mover.start();
            try {
                long waitUntil = System.currentTimeMillis() + 35_000L;
                while (!completed[0]) {
                    long remaining = waitUntil - System.currentTimeMillis();
                    if (remaining <= 0L) {
                        break;
                    }
                    lock.wait(remaining);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        long moveMs = System.currentTimeMillis() - moveStart;
        if (reached[0]) {
            log("Гимбал достиг точки " + shot.label() + " за " + moveMs + " мс");
        } else {
            log("Гимбал НЕ достиг точки " + shot.label() + " за " + moveMs + " мс");
        }
        // Дать механике успокоиться после двух подряд GET_ANGLE с grf=0 в допуске.
        sleep(350L);
        return reached[0];
    }

    private boolean shoot(final PanoPlan.Shot shot) {
        // Две попытки: таймаут команды на последнем кадре почти всегда означает, что
        // камера не ответила, а не что кадр не сделан. Повтор дешевле, чем потерять
        // кадр из готовой панорамы: один недостающий кадр — дырка в сфере.
        for (int attempt = 1; attempt <= 2; attempt++) {
            if (attempt > 1) {
                // Таймаут TAKE_PICTURE не доказывает, был ли кадр принят. Перед повтором
                // требуем отдельное подтверждение idle, иначе не рискуем вторым захватом.
                log("Кадр " + (cursor + 1) + ": проверяю готовность камеры перед повтором");
                if (!awaitCameraReady(plan.size())) {
                    lastError = "камера не подтвердила готовность перед повторным снимком";
                    return false;
                }
            }
            if (shootOnce(shot)) {
                return true;
            }
            if (stopRequested.get()) {
                return false;
            }
        }
        return false;
    }

    /** Одна попытка кадра. true — камера ответила, что приняла снимок. */
    private boolean shootOnce(final PanoPlan.Shot shot) {
        final Object lock = new Object();
        final String[] uri = new String[1];
        final String[] error = new String[1];
        final boolean[] completed = new boolean[1];
        // Обычный одиночный кадр: без isInstaPanoEnabled. Файл сохраняется на камеру.
        camera.takePicture(new CameraClient.Callback<String>() {
            @Override
            public void onResult(String value) {
                synchronized (lock) {
                    uri[0] = value;
                    completed[0] = true;
                    lock.notifyAll();
                }
            }

            @Override
            public void onError(String message) {
                synchronized (lock) {
                    error[0] = message;
                    completed[0] = true;
                    lock.notifyAll();
                }
            }
        });
        synchronized (lock) {
            long deadline = System.currentTimeMillis() + 20_000L;
            try {
                while (!completed[0]) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0L) {
                        break;
                    }
                    lock.wait(remaining);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!completed[0]) {
            lastError = "таймаут ответа TAKE_PICTURE";
            log("Снимок " + (cursor + 1) + " не подтвердился: " + lastError);
            return false;
        }
        if (error[0] != null) {
            // Состояние ERROR ставит внешний shoot(): здесь ещё есть вторая попытка.
            lastError = error[0];
            log("Снимок " + (cursor + 1) + " отклонён: " + error[0]);
            return false;
        }
        if (uri[0] != null) {
            shot.uri = uri[0];
        }
        publishShot(cursor, shot.uri, shot.pan, shot.tilt);
        if (uri[0] == null) {
            // Ответ есть, но URI пустой: файл всё равно сохранён на камеру.
            log("Снимок " + (cursor + 1) + ": камера не вернула URI (файл на камере)");
        }
        return true;
    }

    /**
     * Короткая проверка после последнего кадра.
     *
     * В конце этой панорамы ждать полный цикл не обязательно: файл допишется сам, а
     * следующий запуск отдельно подтвердит idle до первого движения. Даём 1.5 с и
     * проверяем статус один раз, чтобы показать в логе, завершилась ли запись.
     */
    private void awaitWriteTail() {
        sleep(1500L);
        if (camera.isCaptureStuck()) {
            log("Камера ещё пишет последний кадр: файл допишется сам");
        } else {
            log("Камера свободна: последний кадр записан");
        }
    }

    /**
     * Ждёт подтверждённого завершения захвата перед движением гимбала и следующим кадром.
     * Протокол не даёт отдельного сигнала окончания экспозиции при продолжающейся записи,
     * поэтому движение не перекрывается с захватом. После восстановления возвращает false,
     * если камера всё ещё занята или статус не удалось прочитать.
     */
    private boolean awaitWrite() {
        // Камере нужно время записать файл. Без паузы опрос статуса начинается в момент
        // записи и добавляет камере работы — она не справляется и рвёт сессию.
        sleep(500L);
        final Object idleLock = new Object();
        final boolean[] idle = new boolean[1];
        final boolean[] completed = new boolean[1];
        camera.awaitCaptureIdle(25_000L, new CameraClient.Callback<Boolean>() {
            @Override
            public void onResult(Boolean value) {
                synchronized (idleLock) {
                    idle[0] = Boolean.TRUE.equals(value);
                    completed[0] = true;
                    idleLock.notifyAll();
                }
            }

            @Override
            public void onError(String message) {
                synchronized (idleLock) {
                    idle[0] = false;
                    completed[0] = true;
                    idleLock.notifyAll();
                }
            }
        });
        synchronized (idleLock) {
            long deadline = System.currentTimeMillis() + 28_000L;
            try {
                while (!completed[0]) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0L) {
                        break;
                    }
                    idleLock.wait(remaining);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (idle[0]) {
            log("Камера свободна: захват завершён");
            return true;
        }

        if (!camera.isConnected()) {
            log("Нет соединения для проверки готовности камеры");
            return false;
        }

        // Не дождались за 25 с: пробуем восстановить стрим, но не двигаемся и не снимаем,
        // пока отдельный запрос статуса снова не подтвердит idle.
        log("Камера не подтвердила завершение за 25 с: восстанавливаю стрим");
        camera.recoverFromStuckCapture();
        sleep(3000L);
        if (camera.isCaptureStuck()) {
            log("Камера всё ещё занята/статус недоступен: следующую точку не запускаю");
            return false;
        }
        log("Камера разблокирована: захват завершён");
        sleep(settings.getPanoShotDelayMs());
        return true;
    }

    /** Установить режим фото (photo_sub_mode = SINGLE) и дождаться ответа с таймаутом. */
    private boolean enterSingleMode() {
        final Object lock = new Object();
        final boolean[] ok = new boolean[1];
        final boolean[] completed = new boolean[1];
        camera.setPhotoSubMode(ProtoCodes.PhotoSubMode.SINGLE, new CameraClient.Callback<Boolean>() {
            @Override
            public void onResult(Boolean value) {
                synchronized (lock) {
                    ok[0] = Boolean.TRUE.equals(value);
                    completed[0] = true;
                    lock.notifyAll();
                }
            }

            @Override
            public void onError(String message) {
                synchronized (lock) {
                    ok[0] = false;
                    completed[0] = true;
                    lock.notifyAll();
                }
            }
        });
        synchronized (lock) {
            long deadline = System.currentTimeMillis() + 10_000L;
            try {
                while (!completed[0]) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0L) {
                        break;
                    }
                    lock.wait(remaining);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // Сообщение печатает вызывающий: здесь дубль давал две одинаковые строки.
        return completed[0] && ok[0];
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Сколько кадров реально снято: итог не должен выдавать план за результат. */
    private int shotsDone;

    /**
     * Гимбал уже отведён к точке текущего кадра (движение было совмещено с записью
     * предыдущего снимка). Тогда на входе в итерацию повторно не двигаем.
     */
    private boolean positioned;

    private void setState(final State value) {
        state = value;
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) {
                    l.onStateChanged(value);
                }
            }
        });
    }

    private void publishProgress(final int done, final int total) {
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) {
                    l.onProgress(done, total);
                }
            }
        });
    }

    private void publishShot(final int index, final String uri, final float pan, final float tilt) {
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) {
                    l.onShot(index, uri, pan, tilt);
                }
            }
        });
    }

    private void publishError(final String message) {
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) {
                    l.onError(message);
                }
            }
        });
    }

    private void log(final String message) {
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) {
                    l.onLog(message);
                }
            }
        });
    }
}
