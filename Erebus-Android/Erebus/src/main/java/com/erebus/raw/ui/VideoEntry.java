package com.erebus.raw.ui;

import android.net.Uri;

import com.erebus.raw.processor.ContainerMetadata;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class VideoEntry implements Cloneable {
    private final String name;
    private Set<Uri> videoUris;
    private ContainerMetadata metadata;
    private Uri audioUri;
    private Uri gcsvUri;
    private Uri sidecarJsonUri;
    private Uri companionPreviewUri;
    private long totalSizeBytes;
    private boolean alreadyExported;
    private long createdAt;
    private boolean isInternal;
    private boolean isLogVideo;
    private boolean isNormalVideo;
    private boolean isRawPhoto;
    private String logCurveLabel;
    private String logCodecLabel;
    private String logColorNote;
    private float logDurationMs;
    private int logWidth;
    private int logHeight;
    private float logFps;
    private int logBitDepth;
    private int photoWidth;
    private int photoHeight;
    private String photoAspectLabel;
    private String captureDetailsSummary;

    public VideoEntry(String name) {
        this.name = name;
        this.videoUris = new HashSet<>();
    }

    public void setMetadata(ContainerMetadata metadata) {
        this.metadata = metadata;
    }

    public ContainerMetadata getMetadata() {
        return this.metadata;
    }

    public void addVideoUri(Uri videoUri) {
        this.videoUris.add(videoUri);
    }

    public void setAudioUri(Uri audioUri) {
        this.audioUri = audioUri;
    }

    public void setGcsvUri(Uri gcsvUri) {
        this.gcsvUri = gcsvUri;
    }

    public Uri getGcsvUri() {
        return gcsvUri;
    }

    public void setSidecarJsonUri(Uri sidecarJsonUri) {
        this.sidecarJsonUri = sidecarJsonUri;
    }

    public Uri getSidecarJsonUri() {
        return sidecarJsonUri;
    }

    public void setCompanionPreviewUri(Uri companionPreviewUri) {
        this.companionPreviewUri = companionPreviewUri;
    }

    public Uri getCompanionPreviewUri() {
        return companionPreviewUri;
    }

    public void addSizeBytes(long bytes) {
        if (bytes > 0L) {
            this.totalSizeBytes += bytes;
        }
    }

    public long getTotalSizeBytes() {
        return totalSizeBytes;
    }

    public void setAlreadyExported(boolean alreadyExported) {
        this.alreadyExported = alreadyExported;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public boolean isLogVideo() {
        return isLogVideo;
    }

    public boolean isNormalVideo() {
        return isNormalVideo;
    }

    public void setIsNormalVideo(boolean isNormalVideo) {
        this.isNormalVideo = isNormalVideo;
    }

    public void setIsLogVideo(boolean isLogVideo) {
        this.isLogVideo = isLogVideo;
    }

    public boolean isRawPhoto() {
        return isRawPhoto;
    }

    public void setRawPhotoInfo(int width, int height, String aspectLabel) {
        this.isRawPhoto = true;
        this.photoWidth = width;
        this.photoHeight = height;
        this.photoAspectLabel = aspectLabel;
    }

    public void setCaptureDetailsSummary(String summary) {
        this.captureDetailsSummary = summary;
    }

    public String getCaptureDetailsSummary() {
        if (captureDetailsSummary != null && !captureDetailsSummary.isEmpty()) {
            return captureDetailsSummary;
        }
        String datePart = createdAt > 0L
                ? new SimpleDateFormat("d MMM yyyy", Locale.US).format(new Date(createdAt))
                : "Recent";
        if (isRawPhoto) {
            if ("JPEG".equalsIgnoreCase(photoAspectLabel)) {
                return "Captured " + datePart + " · JPEG · Pictures/Erebus";
            }
            if (companionPreviewUri != null) {
                return "Captured " + datePart + " · RAW DNG + JPEG · Pictures/Erebus";
            }
            return "Captured " + datePart + " · RAW DNG · Pictures/Erebus";
        }
        return "Recorded " + datePart + " · " + getFormatLabel();
    }

    public void setLogVideoInfo(
            String curveLabel,
            String codecLabel,
            String colorNote,
            float durationMs,
            int width,
            int height,
            float fps,
            int bitDepth
    ) {
        this.isLogVideo = true;
        this.logCurveLabel = curveLabel;
        this.logCodecLabel = codecLabel;
        this.logColorNote = colorNote;
        this.logDurationMs = durationMs;
        this.logWidth = width;
        this.logHeight = height;
        this.logFps = fps;
        this.logBitDepth = bitDepth;
    }

    public String getLogCurveLabel() {
        return logCurveLabel != null ? logCurveLabel : "LOG";
    }

    public String getLogCodecLabel() {
        return logCodecLabel != null ? logCodecLabel : "MP4";
    }

    public String getLogColorNote() {
        return logColorNote != null ? logColorNote : "Via sidecar JSON";
    }

    public String getName() {
        return name;
    }

    public Set<Uri> getVideoUris() {
        return videoUris;
    }

    public Uri getAudioUri() {
        return audioUri;
    }

    public boolean isAlreadyExported() {
        return alreadyExported;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public boolean isVideoSegment(Uri uri) {
        for (Uri otherUri : this.videoUris) {
            if (uri.equals(otherUri)) {
                return true;
            }
        }
        return false;
    }

    public float getFrameRate() {
        if (isRawPhoto) return 0f;
        if (isLogVideo) return logFps;
        if (this.metadata == null) return 0f;
        return this.metadata.frameRate;
    }

    public int getNumFrames() {
        if (isRawPhoto) return 1;
        if (isLogVideo) {
            if (logDurationMs > 0f && logFps > 0f) {
                return Math.round((logDurationMs / 1000f) * logFps);
            }
            return 0;
        }
        if (this.metadata == null) return 0;
        return this.metadata.numFrames;
    }

    public int getNumParts() {
        if (this.metadata == null) return 0;
        return this.metadata.numSegments;
    }

    public float getDurationMs() {
        if (isRawPhoto) return 0f;
        if (isLogVideo) return logDurationMs;
        if (metadata == null) return 0f;
        float ms = metadata.durationMs;
        if (ms <= 0f && metadata.frameRate > 0f && metadata.numFrames > 0) {
            ms = (metadata.numFrames / metadata.frameRate) * 1000f;
        }
        return ms;
    }

    public String getDurationLabel() {
        if (isRawPhoto) return "";
        float ms = getDurationMs();
        if (ms <= 0f) return "00:00";
        long totalSecs = Math.max(0L, Math.round(ms / 1000.0));
        long mins = totalSecs / 60;
        long remSecs = totalSecs % 60;
        return String.format(Locale.US, "%02d:%02d", mins, remSecs);
    }

    public String getResolutionLabel() {
        if (isRawPhoto) {
            if (photoWidth > 0 && photoHeight > 0) return photoWidth + " × " + photoHeight;
            return "RAW DNG";
        }
        if (isLogVideo && logWidth > 0 && logHeight > 0) {
            return logWidth + " × " + logHeight;
        }
        if (metadata != null && metadata.width > 0 && metadata.height > 0) {
            return metadata.width + " × " + metadata.height;
        }
        return "-- × --";
    }

    public String getShortResolutionBadge() {
        int w = isRawPhoto ? photoWidth : (isLogVideo ? logWidth : (metadata != null ? metadata.width : 0));
        if (w >= 3800) return "4K";
        if (w >= 2500) return "2.8K";
        if (w >= 1900) return "FHD";
        if (w > 0) return "HD";
        return "";
    }

    public String getGridBadgeText() {
        if (isRawPhoto) {
            if ("JPEG".equalsIgnoreCase(photoAspectLabel)) return "JPG";
            return companionPreviewUri != null ? "DNG+JPG" : "DNG";
        }
        if (isNormalVideo) {
            String res = logWidth >= 3800 ? "4K" : (logWidth >= 1900 ? "1080p" : getShortResolutionBadge());
            float fps = getFrameRate();
            String fpsStr = fps > 0f ? String.format(Locale.US, "%.0fp", fps) : "";
            StringBuilder sb = new StringBuilder();
            if (!res.isEmpty()) sb.append(res);
            if (!fpsStr.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(fpsStr);
            }
            if (sb.length() > 0) sb.append(" · ");
            if (name != null && name.contains("_APPLE_HLG10")) {
                sb.append("HLG 10-bit");
            } else if (name != null && name.contains("_APPLE_SDR")) {
                sb.append("SDR");
            } else {
                sb.append("H.264");
            }
            return sb.toString();
        }
        String kind = isLogVideo ? "LOG" : "RAW";
        String res = getShortResolutionBadge();
        float fps = getFrameRate();
        String fpsStr = fps > 0f ? String.format(Locale.US, "%.0f", fps) : "";
        StringBuilder sb = new StringBuilder(kind);
        if (!res.isEmpty()) sb.append(' ').append(res);
        if (!fpsStr.isEmpty()) sb.append(' ').append(fpsStr);
        return sb.toString();
    }

    public String getFilterCategory() {
        if (isRawPhoto) return "PHOTO";
        if (isNormalVideo) return "NORMAL";
        if (isLogVideo) return "LOG";
        return "RAW";
    }

    public String getFormatLabel() {
        if (isRawPhoto) {
            if ("JPEG".equalsIgnoreCase(photoAspectLabel)) return "JPEG";
            return companionPreviewUri != null ? "DNG + JPEG" : "DNG";
        }
        if (isNormalVideo) {
            if (name != null && name.contains("_APPLE_HLG10")) {
                return "HLG 10-bit";
            } else if (name != null && name.contains("_APPLE_SDR")) {
                return "SDR";
            }
            return (logCurveLabel != null && !logCurveLabel.isEmpty() && !"Standard".equalsIgnoreCase(logCurveLabel))
                    ? ("H.264 · " + logCurveLabel)
                    : "H.264";
        }
        if (isLogVideo) {
            String curve = logCurveLabel != null ? logCurveLabel : "LOG";
            String depth = logBitDepth >= 10 ? "10-bit" : "8-bit";
            return curve + " " + depth;
        }
        if (metadata == null || metadata.bitsPerPixel <= 0) return "RAW";
        return "RAW" + metadata.bitsPerPixel;
    }

    public String getFpsLabel() {
        if (isRawPhoto) return photoAspectLabel != null ? photoAspectLabel : "4:3";
        if (isLogVideo) {
            if (logFps <= 0f) return "-- fps";
            if (Math.abs(logFps - 23.976f) < 0.05f) return "23.98 fps";
            return String.format(Locale.US, "%.0f fps", logFps);
        }
        if (metadata == null || metadata.frameRate <= 0f) return "-- fps";
        if (Math.abs(metadata.frameRate - 23.976f) < 0.05f) return "23.98 fps";
        return String.format(Locale.US, "%.0f fps", metadata.frameRate);
    }

    public String getSizeLabel() {
        long bytes = totalSizeBytes;
        if (bytes <= 0L) return "--";
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%d KB", Math.max(1L, bytes / 1024L));
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) return true;
        if (!(obj instanceof VideoEntry)) return false;
        VideoEntry entry = (VideoEntry) obj;
        return entry.getName().equals(this.name);
    }

    public boolean isInternal() {
        return this.isInternal;
    }

    public void setIsInternal(boolean isInternal) {
        this.isInternal = isInternal;
    }

    @Override
    public VideoEntry clone() {
        VideoEntry entry = new VideoEntry(this.name);
        entry.videoUris = new HashSet<>(this.videoUris);
        entry.metadata = this.metadata;
        entry.audioUri = this.audioUri;
        entry.gcsvUri = this.gcsvUri;
        entry.sidecarJsonUri = this.sidecarJsonUri;
        entry.totalSizeBytes = this.totalSizeBytes;
        entry.alreadyExported = this.alreadyExported;
        entry.createdAt = this.createdAt;
        entry.isInternal = this.isInternal;
        entry.isLogVideo = this.isLogVideo;
        entry.isNormalVideo = this.isNormalVideo;
        entry.isRawPhoto = this.isRawPhoto;
        entry.logCurveLabel = this.logCurveLabel;
        entry.logCodecLabel = this.logCodecLabel;
        entry.logColorNote = this.logColorNote;
        entry.logDurationMs = this.logDurationMs;
        entry.logWidth = this.logWidth;
        entry.logHeight = this.logHeight;
        entry.logFps = this.logFps;
        entry.logBitDepth = this.logBitDepth;
        entry.photoWidth = this.photoWidth;
        entry.photoHeight = this.photoHeight;
        entry.photoAspectLabel = this.photoAspectLabel;
        entry.captureDetailsSummary = this.captureDetailsSummary;
        return entry;
    }
}
