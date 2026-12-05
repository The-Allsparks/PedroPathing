package com.pedropathing.revhub.localizers;

import com.pedropathing.localization.Localizer;
import com.pedropathing.localization.MotionState;
import com.pedropathing.localization.MotionStateSource;
import com.pedropathing.math.Pose;
import com.pedropathing.math.Velocity;
import com.qualcomm.hardware.gobilda.GoBildaPinpointDriver;
import com.qualcomm.robotcore.hardware.HardwareMap;

import org.firstinspires.ftc.robotcore.external.navigation.AngleUnit;
import org.firstinspires.ftc.robotcore.external.navigation.DistanceUnit;
import org.firstinspires.ftc.robotcore.external.navigation.Pose2D;
import org.firstinspires.ftc.robotcore.external.navigation.UnnormalizedAngleUnit;

public class PinpointLocalizer implements Localizer {

    // How long INIT may wait for the IMU to leave CALIBRATING before the known pose is written.
    private static final long KNOWN_POSE_WAIT_MS = 2000L;
    // Gap so a heading write is on the board before the next bulk read.
    private static final long DEVICE_SETTLE_MS = 20L;
    // Readback must be inside this of the requested yaw. About 3 degrees.
    private static final double HEADING_TOLERANCE_RAD = 0.05;

    public enum ResetMode {
        RECALIBRATE_IMU,
        RESET_AND_RECALIBRATE_IMU,
        NONE
    }

    private final GoBildaPinpointDriver pinpoint;
    private final DistanceUnit globalDistanceUnit;
    private final ResetMode resetMode;
    private final MotionStateSource source;

    private MotionState motionState;

    public PinpointLocalizer(HardwareMap hardwareMap, PinpointConfig config) {
        this.globalDistanceUnit = config.globalDistanceUnit.get();

        pinpoint = hardwareMap.get(GoBildaPinpointDriver.class, config.name.get());

        pinpoint.setOffsets(config.xPodOffset.get(), config.yPodOffset.get(), config.offsetUnits.get());

        if (config.ticksPerUnit.get().isPresent()) {
            pinpoint.setEncoderResolution(config.ticksPerUnit.get().getAsDouble(), config.encoderResolutionUnit.get());
        } else {
            pinpoint.setEncoderResolution(config.podType.get());
        }

        pinpoint.setEncoderDirections(
                config.xPodDirection.get(),
                config.yPodDirection.get()
        );

        resetMode = config.resetMode.get();
        source = this::readDevice;

        reset();
        update();
    }

    /**
     * Creates a localizer from an injected pose/velocity snapshot. Does not read I2C.
     * Reset and setPose are software-only and do not configure or write the Pinpoint.
     *
     * <p>Values must already be in Pedro units (same as the HardwareMap path would report).
     * The callback may come from a cycle-level cache, a simulator, or a replay.
     */
    public PinpointLocalizer(MotionStateSource source) {
        this.pinpoint = null;
        this.globalDistanceUnit = DistanceUnit.INCH;
        this.resetMode = ResetMode.NONE;
        this.source = source;
        this.motionState = MotionState.zero();
        update();
    }

    private MotionState readDevice() {
        pinpoint.update();

        Pose pose = new Pose(
                pinpoint.getPosX(globalDistanceUnit),
                pinpoint.getPosY(globalDistanceUnit),
                pinpoint.getHeading(AngleUnit.RADIANS)
        );

        Velocity velocity = new Velocity(
                pinpoint.getVelX(globalDistanceUnit),
                pinpoint.getVelY(globalDistanceUnit),
                pinpoint.getHeadingVelocity(UnnormalizedAngleUnit.RADIANS)
        );

        return MotionState.ofVelocity(pose, velocity);
    }

    public void setPose(Pose pose) {
        if (pinpoint != null) {
            pinpoint.setPosition(
                    new Pose2D(
                            globalDistanceUnit,
                            pose.x(),
                            pose.y(),
                            AngleUnit.RADIANS,
                            pose.heading()
                    )
            );
        }

        if (motionState != null) {
            motionState = motionState.withPose(pose);
        } else {
            motionState = MotionState.ofVelocity(pose, Velocity.zero());
        }
    }

    /**
     * Place the robot at a known field pose.
     * X and Y are the same world for every auto. Heading is this auto's nose in that world.
     * The driver faces the opponent. Down, on the left, faces right (-pi/2). Up, on the right,
     * faces left (+pi/2). Flower, on the alliance wall, faces the opponent (0). The raw IMU yaw is not reused.
     * A heading write while the IMU is still calibrating is dropped, and the old yaw stays,
     * so this waits until the board reports {@code READY} and then writes all three.
     *
     * @return true when a following read matches the requested heading, or when there is no device
     */
    public boolean setKnownPose(Pose pose) {
        if (pose == null) {
            return false;
        }
        if (pinpoint != null) {
            awaitReady(KNOWN_POSE_WAIT_MS);
        }
        setPose(pose);
        if (pinpoint == null) {
            return true;
        }
        pauseForDevice();
        update();
        if (headingError(motionState.pose().heading(), pose.heading()) <= HEADING_TOLERANCE_RAD) {
            return true;
        }
        pinpoint.setHeading(pose.heading(), AngleUnit.RADIANS);
        if (motionState != null) {
            motionState = motionState.withPose(pose);
        }
        pauseForDevice();
        update();
        return headingError(motionState.pose().heading(), pose.heading()) <= HEADING_TOLERANCE_RAD;
    }

    private void awaitReady(long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            update();
            GoBildaPinpointDriver.DeviceStatus status = pinpoint.getDeviceStatus();
            if (status == GoBildaPinpointDriver.DeviceStatus.READY) {
                return;
            }
            if (status != GoBildaPinpointDriver.DeviceStatus.CALIBRATING
                    && status != GoBildaPinpointDriver.DeviceStatus.NOT_READY) {
                return;
            }
            pauseForDevice();
        }
    }

    private static void pauseForDevice() {
        try {
            Thread.sleep(DEVICE_SETTLE_MS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static double headingError(double actual, double wanted) {
        double delta = actual - wanted;
        return Math.abs(Math.atan2(Math.sin(delta), Math.cos(delta)));
    }

    @Override
    public void update() {
        motionState = source.state();
    }

    @Override
    public MotionState state() {
        return motionState;
    }

    public void reset() {
        if (pinpoint == null) {
            return;
        }

        if (resetMode == ResetMode.RESET_AND_RECALIBRATE_IMU) {
            pinpoint.resetPosAndIMU();
        } else if (resetMode == ResetMode.RECALIBRATE_IMU) {
            pinpoint.recalibrateIMU();
        }

        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }
}
