package com.erebus.raw.camera;

public class CameraStartupSettings {
    public boolean useUserExposureSettings;
    public int iso;
    public long exposureTime;
    public int frameRate;
    public boolean ois;
    public boolean focusForVideo;
    public int targetRawWidth;
    public int targetRawHeight;

    public CameraStartupSettings(
        boolean useUserExposureSettings,
        int iso,
        long exposureTime,
        int frameRate,
        boolean ois,
        boolean focusForVideo)
    {
        this(useUserExposureSettings, iso, exposureTime, frameRate, ois, focusForVideo, 0, 0);
    }

    public CameraStartupSettings(
        boolean useUserExposureSettings,
        int iso,
        long exposureTime,
        int frameRate,
        boolean ois,
        boolean focusForVideo,
        int targetRawWidth,
        int targetRawHeight)
    {
        this.useUserExposureSettings = useUserExposureSettings;
        this.iso = iso;
        this.exposureTime = exposureTime;
        this.frameRate = frameRate;
        this.ois = ois;
        this.focusForVideo = focusForVideo;
        this.targetRawWidth = targetRawWidth;
        this.targetRawHeight = targetRawHeight;
    }

    @Override
    public String toString() {
        return "CameraStartupSettings{" +
                "useUserExposureSettings=" + useUserExposureSettings +
                ", iso=" + iso +
                ", exposureTime=" + exposureTime +
                ", frameRate=" + frameRate +
                ", ois=" + ois +
                ", focusForVideo=" + focusForVideo +
                '}';
    }
}
