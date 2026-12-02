package com.panoluna.app.camera;

/** Bounded diagnostic SET_ANGLE sequence; deliberately separate from panorama planning. */
public final class AngleTestPlan {
    public static final float MAX_STEP_DEGREES = 5f;
    public static final float MIN_YAW = -180f;
    public static final float MAX_YAW = 180f;
    public static final float MIN_PITCH = GimbalRangePlan.SAFE_PITCH_MIN;
    public static final float MAX_PITCH = GimbalRangePlan.SAFE_PITCH_MAX;

    private AngleTestPlan() { }

    public static boolean isInRange(float yaw, float pitch) {
        return yaw >= MIN_YAW && yaw <= MAX_YAW && GimbalRangePlan.isSafePose(yaw, pitch);
    }

    /** Targets are flat yaw,pitch pairs. Every move is at most five degrees; ends at baseline. */
    public static float[] targets(float yaw, float pitch) {
        if (!isInRange(yaw, pitch)
                || !isInRange(wrapYaw(yaw + MAX_STEP_DEGREES), pitch)
                || !isInRange(wrapYaw(yaw - MAX_STEP_DEGREES), pitch)
                || !isInRange(yaw, pitch + MAX_STEP_DEGREES)
                || !isInRange(yaw, pitch - MAX_STEP_DEGREES)) {
            throw new IllegalArgumentException("baseline too close to documented range edge");
        }
        return new float[] {
                wrapYaw(yaw + 5f), pitch,
                yaw, pitch,
                wrapYaw(yaw - 5f), pitch,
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
        float deltaYaw = GimbalRangePlan.unwrapDelta(currentYaw, requestedYaw);
        float deltaPitch = requestedPitch - currentPitch;
        double distance = Math.hypot(deltaYaw, deltaPitch);
        if (distance > MAX_STEP_DEGREES) {
            float scale = MAX_STEP_DEGREES / (float) distance;
            deltaYaw *= scale;
            deltaPitch *= scale;
        }
        float[] bounded = {wrapYaw(currentYaw + deltaYaw), currentPitch + deltaPitch};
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
            double step = Math.hypot(GimbalRangePlan.unwrapDelta(previousYaw, yaw), pitch - previousPitch);
            if (!isInRange(yaw, pitch) || step > MAX_STEP_DEGREES + 0.0001f) return false;
            previousYaw = yaw;
            previousPitch = pitch;
        }
        return Math.abs(GimbalRangePlan.unwrapDelta(previousYaw, startYaw)) < 0.0001f
                && Math.abs(previousPitch - startPitch) < 0.0001f;
    }

    private static float wrapYaw(float yaw) {
        while (yaw > 180f) yaw -= 360f;
        while (yaw < -180f) yaw += 360f;
        return yaw;
    }
}
