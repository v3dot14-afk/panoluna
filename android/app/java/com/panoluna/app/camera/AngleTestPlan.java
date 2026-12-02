package com.panoluna.app.camera;

/** Bounded diagnostic SET_ANGLE sequence; deliberately separate from panorama planning. */
public final class AngleTestPlan {
    public static final float MAX_STEP_DEGREES = 5f;
    public static final float MIN_YAW = -180f;
    public static final float MAX_YAW = 180f;
    // Conservative limits from the protocol survey for Luna Ultra firmware 1.1.15;
    // not a manufacturer-issued specification, and firmware 1.2.7 may differ.
    public static final float MIN_PITCH = -57f;
    public static final float MAX_PITCH = 90f;
    // The surveyed reachable yaw arc has a hard-stop gap around -125°…-58°.
    // Keep an extra 5° margin because those endpoints are approximate.
    public static final float YAW_GAP_GUARD_MIN = -130f;
    public static final float YAW_GAP_GUARD_MAX = -53f;

    private AngleTestPlan() { }

    public static boolean isInRange(float yaw, float pitch) {
        return yaw >= MIN_YAW && yaw <= MAX_YAW
                && pitch >= MIN_PITCH && pitch <= MAX_PITCH
                && (yaw <= YAW_GAP_GUARD_MIN || yaw >= YAW_GAP_GUARD_MAX);
    }

    /** Targets are flat yaw,pitch pairs. Every move is at most five degrees; ends at baseline. */
    public static float[] targets(float yaw, float pitch) {
        if (!isInRange(yaw, pitch)
                || yaw - MAX_STEP_DEGREES < MIN_YAW || yaw + MAX_STEP_DEGREES > MAX_YAW
                || pitch - MAX_STEP_DEGREES < MIN_PITCH || pitch + MAX_STEP_DEGREES > MAX_PITCH) {
            throw new IllegalArgumentException("baseline too close to documented range edge");
        }
        return new float[] {
                yaw + 5f, pitch,
                yaw, pitch,
                yaw - 5f, pitch,
                yaw, pitch,
                yaw, pitch + 5f,
                yaw, pitch,
                yaw, pitch - 5f,
                yaw, pitch
        };
    }

    /** Clamp an absolute requested pose to a straight-line move no longer than five degrees. */
    public static float[] boundedTarget(float currentYaw, float currentPitch,
                                        float requestedYaw, float requestedPitch) {
        if (!isInRange(currentYaw, currentPitch) || !isInRange(requestedYaw, requestedPitch)) {
            throw new IllegalArgumentException("pose outside conservative safe range");
        }
        float deltaYaw = requestedYaw - currentYaw;
        float deltaPitch = requestedPitch - currentPitch;
        double distance = Math.hypot(deltaYaw, deltaPitch);
        if (distance > MAX_STEP_DEGREES) {
            float scale = MAX_STEP_DEGREES / (float) distance;
            deltaYaw *= scale;
            deltaPitch *= scale;
        }
        float[] bounded = {currentYaw + deltaYaw, currentPitch + deltaPitch};
        if (!isInRange(bounded[0], bounded[1])) {
            throw new IllegalArgumentException("bounded pose outside conservative safe range");
        }
        return bounded;
    }

    public static boolean areAdjacentStepsBounded(float startYaw, float startPitch, float[] targets) {
        if (targets == null || targets.length == 0 || (targets.length & 1) != 0) return false;
        float previousYaw = startYaw;
        float previousPitch = startPitch;
        for (int i = 0; i < targets.length; i += 2) {
            float yaw = targets[i];
            float pitch = targets[i + 1];
            double step = Math.hypot(yaw - previousYaw, pitch - previousPitch);
            if (!isInRange(yaw, pitch) || step > MAX_STEP_DEGREES + 0.0001f) return false;
            previousYaw = yaw;
            previousPitch = pitch;
        }
        return Math.abs(previousYaw - startYaw) < 0.0001f
                && Math.abs(previousPitch - startPitch) < 0.0001f;
    }
}
