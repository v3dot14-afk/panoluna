import com.panoluna.app.proto.*;
import com.panoluna.app.camera.PanoPlan;
import java.util.List;

public final class Smoke {
    static int failures = 0;

    static void check(boolean ok, String what) {
        if (!ok) { failures++; System.out.println("FAIL " + what); }
        else System.out.println("ok   " + what);
    }

    public static void main(String[] args) throws Exception {
        // 1. Кодирование и обратный разбор командного кадра.
        byte[] body = Messages.takePicture(0);
        byte[] frame = Ucd2.command(7, ProtoCodes.TAKE_PICTURE, 4242, body);
        Ucd2.FrameAssembler asm = new Ucd2.FrameAssembler();
        asm.append(frame, frame.length);
        List<Ucd2.Frame> frames = asm.drain();
        check(frames.size() == 1, "один фрейм");
        Ucd2.Frame f = frames.get(0);
        check(f.type == Ucd2.TYPE_FILE, "тип команды");
        check(f.code == ProtoCodes.TAKE_PICTURE, "код takePicture");
        check(f.requestId == 4242, "requestId");
        check(f.direction == Ucd2.DIRECTION_REQUEST, "направление запроса");
        check(f.payload.length == body.length, "длина payload");

        // 2. Два кадра в одном добавленном блоке, перед ними посторонние байты.
        byte[] second = Ucd2.command(8, ProtoCodes.GET_OPTIONS, 4243, Messages.getOptions(11, 20));
        byte[] merged = new byte[3 + frame.length + second.length];
        merged[0] = 'x'; merged[1] = 'y'; merged[2] = 'z';
        System.arraycopy(frame, 0, merged, 3, frame.length);
        System.arraycopy(second, 0, merged, 3 + frame.length, second.length);
        Ucd2.FrameAssembler asm2 = new Ucd2.FrameAssembler();
        asm2.append(merged, merged.length);
        List<Ucd2.Frame> two = asm2.drain();
        check(two.size() == 2, "два фрейма с лишними преамбулами");
        check(two.get(1).code == ProtoCodes.GET_OPTIONS, "код второго фрейма");

        // 3. Кадр, разделённый между двумя добавлениями в буфер.
        Ucd2.FrameAssembler asm3 = new Ucd2.FrameAssembler();
        asm3.append(frame, 10);
        asm3.append(java.util.Arrays.copyOfRange(frame, 10, frame.length), frame.length - 10);
        check(asm3.drain().size() == 1, "фрейм, собранный из двух частей");

        // 4. Установочный кадр.
        byte[] hello = Ucd2.hello(3);
        check(hello.length == 16, "hello 16 байт");
        check(hello[6] == Ucd2.TYPE_STREAM, "hello тип stream");
        check((hello[8] & 0xFF) == 0 && (hello[11] & 0xFF) == 0, "hello нулевая длина");
        check(hello[12] == (byte) 0xf6 && hello[15] == 0x09, "hello токен");

        // 4a. An explicit/default nested state can be idle; an empty response is unknown.
        byte[] idleStatus = new Proto.Writer().message(1,
                new Proto.Writer().int32(ProtoCodes.CaptureStatusField.STATE,
                        ProtoCodes.CaptureState.NOT_CAPTURE).toByteArray()).toByteArray();
        Integer parsedIdle = Messages.captureStateOrNull(idleStatus, true);
        check(parsedIdle != null && parsedIdle == ProtoCodes.CaptureState.NOT_CAPTURE,
                "explicit nested capture state zero is idle");
        byte[] defaultIdleStatus = new Proto.Writer().message(1, new byte[0]).toByteArray();
        check(Messages.captureStateOrNull(defaultIdleStatus, true)
                        == ProtoCodes.CaptureState.NOT_CAPTURE,
                "empty nested status uses the protobuf default state zero");
        check(Messages.captureStateOrNull(new byte[0], true) == null,
                "missing outer capture status remains unknown, not idle");

        // 5. Гимбал: поле 1 = 1 (MOVE), вложенное поле 2 с кодированием zig-zag.
        byte[] move = Messages.gimbalMove(-40, 60);
        Proto.Reader r = new Proto.Reader(move);
        check(r.intOrNull(1) != null && r.intOrNull(1) == 1, "гимбал действие MOVE");
        Proto.Field nestedField = r.find(2);
        check(nestedField != null && nestedField.isLength(), "гимбал вложенный payload");
        byte[] nested = nestedField.length;
        Proto.Reader n = new Proto.Reader(nested);
        Proto.Field fx = n.find(1);
        Proto.Field fy = n.find(2);
        int vx = fx == null ? 0 : fx.asSInt();
        int vy = fy == null ? 0 : fy.asSInt();
        check(vx == 60, "гимбал ось1 (вертикальная) 60, получено " + vx);
        check(vy == -40, "гимбал ось2 (горизонтальная) -40, получено " + vy);
        byte[] officialMove = Messages.gimbalMoveWithOfficialFlag(-40, 60);
        Proto.Reader officialReader = new Proto.Reader(officialMove);
        Integer officialFlag = officialReader.intOrNull(4);
        check(officialFlag != null && officialFlag == 4,
                "диагностический MOVE совпадает с наблюдаемым официальным field4=4");
        check(officialReader.intOrNull(1) != null && officialReader.intOrNull(1) == 1,
                "diagnostic MOVE keeps action 1");

        // 6. Остановка гимбала.
        byte[] stop = Messages.gimbalMove(0, 0);
        check(stop.length == 4 && (stop[0] & 0xFF) == 0x08 && stop[1] == 1
                && (stop[2] & 0xFF) == 0x12 && stop[3] == 0, "stop = 08 01 12 00");

        // 6а. GET_ANGLE — только запрос текущего положения, без параметров движения.
        byte[] getAngle = Messages.gimbalGetAngle();
        check(getAngle.length == 2 && (getAngle[0] & 0xFF) == 0x08
                        && (getAngle[1] & 0xFF) == 0x06,
                "GET_ANGLE payload = 08 06");
        Proto.Writer angleReply = new Proto.Writer();
        angleReply.int32(1, 0).float32(2, 1.25f).float32(3, -2.5f).float32(4, 180f);
        Messages.GimbalAngleResponse parsedAngle =
                Messages.gimbalAngleResponse(angleReply.toByteArray());
        check(parsedAngle.grf != null && parsedAngle.grf == 0, "GET_ANGLE grf разобран");
        check(parsedAngle.roll != null && Math.abs(parsedAngle.roll - 1.25f) < 0.001f,
                "GET_ANGLE roll разобран как float");
        check(parsedAngle.pitch != null && Math.abs(parsedAngle.pitch + 2.5f) < 0.001f,
                "GET_ANGLE pitch разобран как float");
        check(parsedAngle.yaw != null && Math.abs(parsedAngle.yaw - 180f) < 0.001f,
                "GET_ANGLE yaw разобран как float");
        check(parsedAngle.rawHex.length() > 0, "GET_ANGLE сохраняет исходный ответ");

        // 6а.1. SET_ANGLE: по схеме action 5 + поле угла 5 (roll/pitch/yaw floats).
        byte[] setAngle = Messages.gimbalSetAngle(0f, 10f, 30f);
        StringBuilder setAngleHex = new StringBuilder();
        for (byte b : setAngle) setAngleHex.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
        check("08052a0a15000020411d0000f041".equals(setAngleHex.toString()),
                "SET_ANGLE payload совпадает с описанной схемой");

        // 6а.2. GET/SET фотографии кодируют типы отдельно от вложенных значений.
        byte[] getPhoto = Messages.getPhotographyOptions(6, 39, 35);
        Proto.Reader getPhotoReader = new Proto.Reader(getPhoto);
        check(getPhotoReader.intOrNull(1) == 39 && getPhotoReader.intOrNull(2) == 6,
                "GET_PHOTOGRAPHY_OPTIONS содержит тип и PHOTO FunctionMode");
        Proto.Writer photoValues = new Proto.Writer();
        photoValues.int32(39, 5600);
        byte[] setPhoto = Messages.setPhotographyOptions(6, new int[]{39}, photoValues.toByteArray());
        Proto.Reader setPhotoReader = new Proto.Reader(setPhoto);
        Proto.Field optionValueField = setPhotoReader.find(2, 39);
        check(setPhotoReader.intOrNull(1) == 39 && setPhotoReader.intOrNull(3) == 6
                        && optionValueField != null && optionValueField.asInt() == 5600,
                "SET_PHOTOGRAPHY_OPTIONS содержит вложенный тип и значение");

        // 6б. Объявление прямого эфира: SET_ACCESS_CAMERA_FILE_STATE(LIVE_VIEW=5) = 08 05.
        // По данным Ripwords, команда разворачивает камеру до START_LIVE_STREAM; без потока гимбал заблокирован.
        byte[] announce = Messages.setAccessCameraFileState(5);
        check(announce.length == 2 && (announce[0] & 0xFF) == 0x08 && announce[1] == 5,
                "live-view объявление = 08 05");
        check(ProtoCodes.SET_ACCESS_CAMERA_FILE_STATE == 118,
                "код SET_ACCESS_CAMERA_FILE_STATE = 118");

        // 7. Полный план: 6 + 7 + 7 + 6 горизонтальных кадров, затем зенит.
        PanoPlan plan27 = PanoPlan.shot27();
        check(Math.abs(PanoPlan.EDGE_INSET_DEG - 1.5f) < 0.001f,
                "отступ внутрь опубликованных пределов равен 1,5°");
        check(plan27.size() == 27 && plan27.getRows() == 4 && plan27.getColumns() == 7,
                "производственный план 27 кадров, четыре ряда, максимум семь кадров");
        int[] rowCounts = new int[4];
        float[] rowTilts = new float[4];
        boolean allInsideWorkingLimits = true;
        for (PanoPlan.Shot shot : plan27.shots()) {
            if (!shot.zenith) {
                rowCounts[shot.row]++;
                rowTilts[shot.row] = shot.tilt;
                if (shot.pan < PanoPlan.PAN_MIN_DEG - 0.001f
                        || shot.pan > PanoPlan.PAN_MAX_DEG + 0.001f
                        || shot.tilt < -57f || shot.tilt > 120f) {
                    allInsideWorkingLimits = false;
                }
            }
        }
        check(rowCounts[0] == 6 && rowCounts[1] == 7 && rowCounts[2] == 7 && rowCounts[3] == 6,
                "строки содержат 6/7/7/6 кадров");
        check(allInsideWorkingLimits, "все абсолютные цели внутри рабочего контура производителя");
        check(Math.abs(PanoPlan.PAN_MIN_DEG - (-55.5f)) < 0.001f
                        && Math.abs(PanoPlan.PAN_MAX_DEG - 233.5f) < 0.001f,
                "Pan отстоит на 1,5° от каждого опубликованного края");
        check(Math.abs(rowTilts[0] + 55.5f) < 0.001f
                        && Math.abs(rowTilts[1] + 18.5f) < 0.001f
                        && Math.abs(rowTilts[2] - 18.5f) < 0.001f
                        && Math.abs(rowTilts[3] - 55.5f) < 0.001f,
                "четыре вертикальные полосы равномерны и симметричны");
        PanoPlan.Shot row2First = plan27.shots().get(6);
        PanoPlan.Shot row2Last = plan27.shots().get(12);
        PanoPlan.Shot row3First = plan27.shots().get(13);
        PanoPlan.Shot row3Last = plan27.shots().get(19);
        check(Math.abs(row2First.pan - PanoPlan.PAN_MAX_DEG) < 0.001f
                        && Math.abs(row2Last.pan - PanoPlan.PAN_MIN_DEG) < 0.001f
                        && Math.abs(row3First.pan - PanoPlan.PAN_MIN_DEG) < 0.001f
                        && Math.abs(row3Last.pan - PanoPlan.PAN_MAX_DEG) < 0.001f,
                "кадр 1 и 7 средней строки достигают guarded Pan краёв в змейке");
        boolean uniformMiddleRows = true;
        for (int row = 1; row <= 2; row++) {
            float expectedGap = (PanoPlan.PAN_MAX_DEG - PanoPlan.PAN_MIN_DEG) / 6f;
            float previous = Float.NaN;
            for (PanoPlan.Shot shot : plan27.shots()) {
                if (shot.row != row) continue;
                if (!Float.isNaN(previous)
                        && Math.abs(Math.abs(shot.pan - previous) - expectedGap) > 0.002f) {
                    uniformMiddleRows = false;
                }
                previous = shot.pan;
            }
        }
        check(uniformMiddleRows, "пять промежуточных точек равномерно распределены между краями");
        check(plan27.getOverlapPercent() == 26,
                "минимальное расчётное перекрытие горизонтальной сетки около 26%");
        PanoPlan.Shot zenith = plan27.shots().get(26);
        check(zenith.index == 26 && zenith.zenith && zenith.row == 4
                        && Math.abs(zenith.pan - 89f) < 0.001f && Math.abs(zenith.tilt - 90f) < 0.001f,
                "27-й кадр — центральная абсолютная цель зенита");
        check(Math.abs(PanoPlan.nadirGapDegrees() - 3.35f) < 0.02f,
                "нижний край изображения оставляет около 3,35° непокрытого надира");
        check(Math.abs(com.panoluna.app.camera.GimbalRangePlan.yawFromPan(-55.5f) + 55.5f) < 0.001f
                        && Math.abs(com.panoluna.app.camera.GimbalRangePlan.yawFromPan(233.5f)
                        - (-126.5f)) < 0.001f
                        && Math.abs(com.panoluna.app.camera.GimbalRangePlan.panFromYaw(-126.5f)
                        - 233.5f) < 0.001f,
                "крайние Pan-цели плана переходят в знаковый yaw SET_ANGLE через wrap");
        boolean everyPanIsAbsoluteTarget = true;
        for (PanoPlan.Shot shot : plan27.shots()) {
            float yaw = com.panoluna.app.camera.GimbalRangePlan.yawFromPan(shot.pan);
            if (Math.abs(com.panoluna.app.camera.GimbalRangePlan.panFromYaw(yaw) - shot.pan) > 0.001f) {
                everyPanIsAbsoluteTarget = false;
            }
        }
        check(everyPanIsAbsoluteTarget,
                "все 27 целей плана обратимо переводятся в yaw SET_ANGLE и назад");
        check(Math.abs(PanoPlan.ROW_PITCH_STEP_DEG - 37f) < 0.001f
                        && Math.abs(PanoPlan.ZENITH_PITCH_DEG - 90f) < 0.001f
                        && Math.abs(PanoPlan.YAW_PITCH_TOLERANCE_DEG - 1.25f) < 0.001f
                        && PanoPlan.YAW_PITCH_REST_FALLBACK_DEG > PanoPlan.YAW_PITCH_TOLERANCE_DEG,
                "допуски прибытия и вертикальный шаг заданы явно");

        // 7а. Пользовательская раскладка меняет только абсолютные углы, но сохраняет 27 кадров.
        float[] customPitches = {-50f, -12f, 22f, 70f};
        PanoPlan customPlan = PanoPlan.shot27(-50f, 220f, customPitches);
        check(customPlan.size() == 27 && customPlan.getRowShotCount(0) == 6
                        && customPlan.getRowShotCount(1) == 7
                        && customPlan.getRowShotCount(2) == 7
                        && customPlan.getRowShotCount(3) == 6,
                "редактируемые углы не меняют фиксированную сетку 6/7/7/6 + зенит");
        check(Math.abs(customPlan.shots().get(0).pan - (-50f)) < 0.001f
                        && Math.abs(customPlan.shots().get(6).pan - 220f) < 0.001f
                        && Math.abs(customPlan.shots().get(12).pan - (-50f)) < 0.001f
                        && Math.abs(customPlan.shots().get(26).tilt - 90f) < 0.001f,
                "пользовательские Pan-края остаются крайними точками средних рядов, зенит фиксирован");
        check(Math.abs(customPlan.getRowPitch(0) - (-50f)) < 0.001f
                        && Math.abs(customPlan.getRowPitch(3) - 70f) < 0.001f,
                "четыре пользовательских Pitch-угла применены снизу вверх");
        check(!PanoPlan.isValidDistribution(-55.6f, 220f, customPitches)
                        && !PanoPlan.isValidDistribution(-50f, 233.6f, customPitches)
                        && !PanoPlan.isValidDistribution(-50f, 220f,
                                new float[]{-55.6f, -12f, 22f, 70f})
                        && !PanoPlan.isValidDistribution(-50f, 220f,
                                new float[]{-50f, 22f, 20f, 70f})
                        && !PanoPlan.isValidDistribution(-50f, 220f,
                                new float[]{-50f, -10f, 30f, 90f}),
                "настройки раскладки блокируют углы за производственными границами, зазенитный ряд и неверный порядок Pitch");
        check(PanoPlan.isValidDistribution(-55.5f, 233.5f,
                        new float[]{-55.5f, -20f, 20f, 89.9f})
                        && Math.abs(PanoPlan.MAX_EDITABLE_PITCH_DEG - 89.9f) < 0.001f,
                "крайние Pan/Pitch-поля остаются внутри производителя, зенит зарезервирован для кадра 27");

        // 9. Экспериментальный angle-test: только документированный диапазон, шаг ≤5°, возврат.
        float[] angleTargets = com.panoluna.app.camera.AngleTestPlan.targets(0f, 0f);
        check(com.panoluna.app.camera.AngleTestPlan.areAdjacentStepsBounded(0f, 0f, angleTargets),
                "angle-test: безопасные шаги и возврат к исходной позе");
        check(angleTargets.length == 16, "angle-test: yaw/pitch в обе стороны и возврат");
        check(!com.panoluna.app.camera.AngleTestPlan.isInRange(181f, 0f)
                        && !com.panoluna.app.camera.AngleTestPlan.isInRange(0f, 116f)
                        && !com.panoluna.app.camera.AngleTestPlan.isInRange(-100f, 0f),
                "angle-test: отсекает края с запасом и yaw wrap gap");
        check(Math.abs(com.panoluna.app.camera.GimbalRangePlan.panFromYaw(-57f) + 57f) < 0.001f
                        && Math.abs(com.panoluna.app.camera.GimbalRangePlan.panFromYaw(-125f) - 235f) < 0.001f
                        && Math.abs(com.panoluna.app.camera.GimbalRangePlan.panFromYaw(-180f) - 180f) < 0.001f,
                "manufacturer Pan range maps through signed GET yaw wrap");
        check(Math.abs(com.panoluna.app.camera.GimbalRangePlan.nextPan(179f, 179f, -179f) - 181f) < 0.001f,
                "опрос GET_ANGLE разворачивает yaw при переходе через ±180°");
        float[] surveyTargets = com.panoluna.app.camera.GimbalRangePlan.surveyTargets(0f, 0f);
        check(surveyTargets.length == 16
                        && Math.abs(surveyTargets[0] - (-52f)) < 0.001f
                        && Math.abs(surveyTargets[4] - 230f) < 0.001f
                        && Math.abs(surveyTargets[9] - (-52f)) < 0.001f
                        && Math.abs(surveyTargets[13] - 115f) < 0.001f,
                "MOVE survey approaches all four controllable edges with five-degree margin");
        boolean rejectsNearEdgeBaseline = false;
        try { com.panoluna.app.camera.GimbalRangePlan.surveyTargets(0f, 112f); }
        catch (IllegalArgumentException expected) { rejectsNearEdgeBaseline = true; }
        check(rejectsNearEdgeBaseline, "MOVE survey requires a central recoverable baseline");
        float[] bounded = com.panoluna.app.camera.AngleTestPlan.boundedTarget(0f, 0f, 8f, 0f);
        check(Math.abs(bounded[0] - 5f) < 0.001f && Math.abs(bounded[1]) < 0.001f,
                "angle-test: ограничивает фактический шаг от последнего readback до 5°");
        float[] boundedBack = com.panoluna.app.camera.AngleTestPlan.boundedTarget(
                bounded[0], bounded[1], -5f, 0f);
        float[] boundedFinal = com.panoluna.app.camera.AngleTestPlan.boundedTarget(
                boundedBack[0], boundedBack[1], -5f, 0f);
        check(Math.hypot(boundedBack[0] - bounded[0], boundedBack[1] - bounded[1]) <= 5.001
                        && Math.hypot(boundedFinal[0] - boundedBack[0],
                        boundedFinal[1] - boundedBack[1]) <= 5.001
                        && Math.hypot(boundedFinal[0] + 5f, boundedFinal[1]) < 0.001,
                "angle-test: длинный возврат разбивается на отдельные ограниченные шаги");
        boolean rejectsEdge = false;
        try { com.panoluna.app.camera.AngleTestPlan.targets(-130f, 0f); }
        catch (IllegalArgumentException expected) { rejectsEdge = true; }
        check(rejectsEdge, "angle-test: отменяет серию рядом с границей диапазона");

        System.out.println(failures == 0 ? "ВСЁ OK" : failures + " ОШИБОК");
        if (failures != 0) System.exit(1);
    }

    static int zigzagDecode(int value) {
        return (value & 1) == 0 ? (value >>> 1) : -((value >>> 1) + 1);
    }
}
