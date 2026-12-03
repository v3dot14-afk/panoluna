package com.panoluna.app.proto;

import java.util.List;

/**
 * Чистые функции для полезные данные protobuf: сериализация аргументов команд и разбор ответов.
 *
 * Методы только формируют/читают байты — сами ничего не отправляют и не меняют на камере.
 * Фактические сетевые вызовы находятся в {@code CameraClient}; перед добавлением нового
 * setter нужно проверить его реальные call sites и семантику ответа прошивки.
 */
public final class Messages {

    private Messages() {
    }

    /** Поля GetOptions: repeated OptionType option_types = 1. */
    public static byte[] getOptions(int... types) {
        Proto.Writer w = new Proto.Writer();
        for (int type : types) {
            w.int32(ProtoCodes.FIELD_OPTION_TYPES, type);
        }
        return w.toByteArray();
    }

    /** Поля SetOptions: repeated OptionType option_types = 1; Options value = 2. */
    public static byte[] setOption(int optionType, int field, int value) {
        Proto.Writer nested = new Proto.Writer();
        nested.int32(field, value);
        Proto.Writer w = new Proto.Writer();
        w.int32(ProtoCodes.FIELD_OPTION_TYPES, optionType);
        w.message(ProtoCodes.FIELD_OPTIONS_VALUE, nested.toByteArray());
        return w.toByteArray();
    }

    /** Поля TakePicture: Mode mode = 1; bool isInstaPanoEnabled = 5. */
    public static byte[] takePicture(int mode) {
        Proto.Writer w = new Proto.Writer();
        if (mode != 0) {
            w.int32(1, mode);
        }
        return w.toByteArray();
    }

    /**
     * TakePicture для встроенной панорамы: mode NORMAL (0, поле опущено),
     * isInstaPanoEnabled=true в поле 5. Для такого снимка камера должна быть в режиме
     * панорамы (photo_sub_mode = PHOTO_INSTA_PANO).
     */
    public static byte[] takePicturePano() {
        Proto.Writer w = new Proto.Writer();
        w.bool(5, true);
        return w.toByteArray();
    }

    /** Поля SetAccessCameraFileState: AccessState access_state = 1; значение 5 — live view. */
    public static byte[] setAccessCameraFileState(int accessState) {
        Proto.Writer w = new Proto.Writer();
        w.int32(1, accessState);
        return w.toByteArray();
    }

    /**
     * Поля StartLiveStream: bool enable_video = 2; uint32 video_bitrate = 6;
     * VideoResolution resolution = 7; bool enable_gyro = 8;
     * uint32 video_bitrate1 = 9; VideoResolution resolution1 = 10.
     *
     * Данные совпадают с проверенным приложением-образцом: команда запускает передачу
     * предпросмотра, необходимую для реакции гимбала.
     */
    public static byte[] startLiveStream() {
        Proto.Writer w = new Proto.Writer();
        w.int32(ProtoCodes.StartLiveStreamField.ENABLE_VIDEO, 1);
        w.int32(ProtoCodes.StartLiveStreamField.VIDEO_BITRATE, 40);
        w.int32(ProtoCodes.StartLiveStreamField.RESOLUTION, ProtoCodes.VideoResolution.RES_1440_720P30);
        w.int32(ProtoCodes.StartLiveStreamField.ENABLE_GYRO, 1);
        w.int32(ProtoCodes.StartLiveStreamField.VIDEO_BITRATE_1, 40);
        w.int32(ProtoCodes.StartLiveStreamField.RESOLUTION_1, ProtoCodes.VideoResolution.RES_480_240P30);
        return w.toByteArray();
    }

    /** Устанавливает photo_sub_mode (PHOTO_SINGLE или PHOTO_INSTA_PANO) командой SET_OPTIONS. */
    public static byte[] setPhotoSubMode(int subMode) {
        return setOption(ProtoCodes.OptionType.PHOTO_SUB_MODE,
                ProtoCodes.OptionsField.PHOTO_SUB_MODE, subMode);
    }

    /**
     * Вектор управления гимбалом.
     *
     * Интерфейс задаёт горизонтальную и вертикальную оси в диапазоне −100…100; камера
     * использует повёрнутые оси: device_x — вертикаль, device_y — горизонталь. Нулевой
     * вектор формирует точную последовательность {@code 08 01 12 00} — команду остановки.
     */
    public static byte[] gimbalMove(int horizontal, int vertical) {
        horizontal = clamp(horizontal, -100, 100);
        vertical = clamp(vertical, -100, 100);
        Proto.Writer axes = new Proto.Writer();
        if (vertical != 0) {
            axes.sint32(1, vertical);
        }
        if (horizontal != 0) {
            axes.sint32(2, horizontal);
        }
        Proto.Writer w = new Proto.Writer();
        w.int32(1, ProtoCodes.GimbalAction.MOVE);
        w.message(2, axes.toByteArray());
        return w.toByteArray();
    }

    /**
     * Пробный MOVE в форме, наблюдавшейся в официальном приложении Insta360: с полем 4=4.
     * Значение поля 4 не имеет доказанной семантики, поэтому обычный путь панорамы не меняется.
     */
    public static byte[] gimbalMoveWithOfficialFlag(int horizontal, int vertical) {
        horizontal = clamp(horizontal, -100, 100);
        vertical = clamp(vertical, -100, 100);
        Proto.Writer axes = new Proto.Writer();
        if (vertical != 0) axes.sint32(1, vertical);
        if (horizontal != 0) axes.sint32(2, horizontal);
        Proto.Writer w = new Proto.Writer();
        w.int32(1, ProtoCodes.GimbalAction.MOVE);
        w.message(2, axes.toByteArray());
        w.int32(4, 4);
        return w.toByteArray();
    }

    /** SET_ANGLE: action 5, вложенный угол {roll=1, pitch=2, yaw=3}, градусы. */
    public static byte[] gimbalSetAngle(float roll, float pitch, float yaw) {
        if (!isFinite(roll) || !isFinite(pitch) || !isFinite(yaw)) {
            throw new IllegalArgumentException("угол должен быть конечным числом");
        }
        Proto.Writer angle = new Proto.Writer();
        if (roll != 0f) angle.float32(1, roll);
        if (pitch != 0f) angle.float32(2, pitch);
        if (yaw != 0f) angle.float32(3, yaw);
        Proto.Writer request = new Proto.Writer();
        request.int32(1, ProtoCodes.GimbalAction.SET_ANGLE);
        request.message(5, angle.toByteArray());
        return request.toByteArray();
    }

    /** GetPhotographyOptions: repeated type=1 и FunctionMode=2. */
    public static byte[] getPhotographyOptions(int functionMode, int... types) {
        Proto.Writer request = new Proto.Writer();
        if (types != null) {
            for (int type : types) {
                request.int32(1, type);
            }
        }
        request.int32(2, functionMode);
        return request.toByteArray();
    }

    /** SetPhotographyOptions: repeated type=1, nested values=2, FunctionMode=3. */
    public static byte[] setPhotographyOptions(int functionMode, int[] types,
                                               byte[] optionValues) {
        Proto.Writer request = new Proto.Writer();
        if (types != null) {
            for (int type : types) {
                request.int32(1, type);
            }
        }
        request.message(2, optionValues == null ? new byte[0] : optionValues);
        request.int32(3, functionMode);
        return request.toByteArray();
    }

    private static boolean isFinite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }

    /** Действие гимбала без осей: только поле 1. */
    public static byte[] gimbalAction(int action) {
        Proto.Writer w = new Proto.Writer();
        w.int32(1, action);
        return w.toByteArray();
    }

    /** Формирует запрос только для чтения GIMBAL_ACTION_GET_ANGLE (6). */
    public static byte[] gimbalGetAngle() {
        return gimbalAction(ProtoCodes.GimbalAction.GET_ANGLE);
    }

    /** Ответ GET_ANGLE с исходными байтами protobuf для диагностики прошивки. */
    public static final class GimbalAngleResponse {
        public Integer grf;
        public Float roll;
        public Float pitch;
        public Float yaw;
        public String rawHex;
    }

    public static GimbalAngleResponse gimbalAngleResponse(byte[] payload) {
        GimbalAngleResponse result = new GimbalAngleResponse();
        Proto.Reader reader = new Proto.Reader(payload);
        for (Proto.Field field : reader.fields()) {
            if (field.number == 1 && field.isVarint()) {
                result.grf = field.asInt();
            } else if (field.number >= 2 && field.number <= 4
                    && field.wireType == Proto.WIRE_FIXED32) {
                float value = field.asFloat();
                if (field.number == 2) {
                    result.roll = value;
                } else if (field.number == 3) {
                    result.pitch = value;
                } else {
                    result.yaw = value;
                }
            }
        }
        StringBuilder hex = new StringBuilder();
        if (payload != null) {
            for (byte value : payload) {
                if (hex.length() > 0) {
                    hex.append(' ');
                }
                hex.append(String.format(java.util.Locale.US, "%02X", value & 0xFF));
            }
        }
        result.rawHex = hex.length() == 0 ? "<empty>" : hex.toString();
        return result;
    }

    /** Задаёт аппаратный уровень скорости гимбала: 1 — низкий, 2 — средний, 3 — высокий. */
    public static byte[] setGimbalSpeed(int level) {
        Proto.Writer inner = new Proto.Writer();
        inner.int32(2, level);
        Proto.Writer middle = new Proto.Writer();
        middle.message(0x55, inner.toByteArray());
        Proto.Writer w = new Proto.Writer();
        w.int32(1, 0x55);
        w.message(2, middle.toByteArray());
        w.int32(3, 0x06);
        return w.toByteArray();
    }

    /** Поля GetFileList: MediaType media_type = 1; uint32 start = 2; uint32 limit = 3. */
    public static byte[] getFileList(int mediaType, int start, int limit) {
        Proto.Writer w = new Proto.Writer();
        w.int32(1, mediaType);
        w.int32(2, start);
        w.int32(3, limit);
        return w.toByteArray();
    }

    /** Поля GetFileExtra: string uri = 1; uint32 extra_type = 2. */
    public static byte[] getFileExtra(String uri, int extraType) {
        Proto.Writer w = new Proto.Writer();
        w.string(1, uri);
        w.int32(2, extraType);
        return w.toByteArray();
    }

    public static byte[] setFileExtra(String uri, int extraType, byte[] data) {
        Proto.Writer w = new Proto.Writer();
        w.string(1, uri);
        w.int32(2, extraType);
        w.bytes(3, data);
        return w.toByteArray();
    }

    // ---- Разбор ответов ----

    /** Путь к только что записанному снимку: TakePictureResponse.image.uri. */
    public static String photoUri(byte[] payload) {
        Proto.Reader r = new Proto.Reader(payload);
        String uri = r.stringOrNull(ProtoCodes.PhotoField.IMAGE, ProtoCodes.PhotoField.URI);
        if (uri == null || uri.length() == 0) {
            return null;
        }
        return uri;
    }

    /** CameraCaptureStatus: state=1; в ответе GET сообщение вложено в поле 1. */
    public static Integer captureStateOrNull(byte[] payload, boolean nested) {
        Proto.Reader r = new Proto.Reader(payload);
        Integer state = nested
                ? r.intOrNull(1, ProtoCodes.CaptureStatusField.STATE)
                : r.intOrNull(ProtoCodes.CaptureStatusField.STATE);
        if (state == null && nested) {
            Proto.Field status = r.find(1);
            // Пустое вложенное proto-сообщение означает значения по умолчанию (state=0).
            // Полностью пустой/неверный ответ GET не содержит внешнего поля и остаётся unknown.
            if (status != null && status.isLength() && status.length.length == 0) {
                return ProtoCodes.CaptureState.NOT_CAPTURE;
            }
        }
        return state;
    }

    /** Для потребителей без решений о готовности; проверки idle должны использовать OrNull. */
    public static int captureState(byte[] payload, boolean nested) {
        Integer state = captureStateOrNull(payload, nested);
        return state == null ? ProtoCodes.CaptureState.NOT_CAPTURE : state;
    }

    public static Integer captureSeconds(byte[] payload, boolean nested) {
        Proto.Reader r = new Proto.Reader(payload);
        return nested
                ? r.intOrNull(1, ProtoCodes.CaptureStatusField.CAPTURE_TIME)
                : r.intOrNull(ProtoCodes.CaptureStatusField.CAPTURE_TIME);
    }

    /** Поля GetFileListResp: repeated string uri = 1; uint32 total_count = 2. */
    public static String[] fileListUris(byte[] payload) {
        Proto.Reader r = new Proto.Reader(payload);
        java.util.List<FieldList> list = new java.util.ArrayList<FieldList>();
        for (Proto.Field f : r.fields()) {
            if (f.number == 1 && f.isLength()) {
                list.add(new FieldList(f.asString()));
            }
        }
        String[] out = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            out[i] = list.get(i).value;
        }
        return out;
    }

    public static Integer fileListTotal(byte[] payload) {
        return new Proto.Reader(payload).intOrNull(2);
    }

    /** Значения находятся в поле 2 ответа GetPhotographyOptionsResp. */
    public static byte[] photographyOptionsValue(byte[] payload) {
        Proto.Field f = new Proto.Reader(payload).find(2);
        return f == null ? new byte[0] : f.length;
    }

    /** Options: значение находится в поле 2 ответа GetOptionsResp. */
    public static byte[] optionsValue(byte[] payload) {
        Proto.Field f = new Proto.Reader(payload).find(ProtoCodes.FIELD_OPTIONS_VALUE);
        return f == null ? new byte[0] : f.length;
    }

    private static final class FieldList {
        final String value;

        FieldList(String value) {
            this.value = value;
        }
    }

    private static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }
}
