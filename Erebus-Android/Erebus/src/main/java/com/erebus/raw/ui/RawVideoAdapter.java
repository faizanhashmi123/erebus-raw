package com.erebus.raw.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import androidx.exifinterface.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.erebus.raw.R;
import com.erebus.raw.camera.AsyncNativeCameraOps;
import com.erebus.raw.processor.ContainerMetadata;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

public class RawVideoAdapter extends RecyclerView.Adapter<RawVideoAdapter.ViewHolder> implements
        AsyncNativeCameraOps.ContainerListener
{
    private final Context mContext;

    public interface OnClipActionListener {
        void onClipClicked(VideoEntry entry, Bitmap thumbnail);
        void onClipLongPressed(VideoEntry entry);
        void onSelectionChanged(int selectedCount);
        void onMetadataOrPreviewUpdated(VideoEntry entry, Bitmap thumbnail, boolean isQueued, int progress);
    }

    static class Item {
        final VideoEntry entry;
        int progress;
        boolean isQueued;
        boolean queriedMetadata;
        List<Bitmap> previewImages;

        Item(VideoEntry entry) {
            this.entry = entry;
            this.progress = -1;
            this.queriedMetadata = false;
        }
    }

    private final List<Item> mAllItems;
    private final List<Item> mItems;
    private String mActiveFilter = "ALL";
    private final OnClipActionListener mListener;
    private final AsyncNativeCameraOps mNativeOps;
    private boolean mSelectionMode = false;
    private final java.util.Set<String> mSelectedNames = new java.util.HashSet<>();

    public boolean isSelectionMode() {
        return mSelectionMode;
    }

    public void setSelectionMode(boolean enabled) {
        mSelectionMode = enabled;
        if (!enabled) mSelectedNames.clear();
        notifyDataSetChanged();
        mListener.onSelectionChanged(mSelectedNames.size());
    }

    public void toggleSelection(VideoEntry entry) {
        if (entry == null) return;
        String key = entry.getName();
        if (mSelectedNames.contains(key)) {
            mSelectedNames.remove(key);
        } else {
            mSelectedNames.add(key);
        }
        notifyDataSetChanged();
        mListener.onSelectionChanged(mSelectedNames.size());
    }

    public void selectAllVisible() {
        mSelectionMode = true;
        for (Item item : mItems) {
            mSelectedNames.add(item.entry.getName());
        }
        notifyDataSetChanged();
        mListener.onSelectionChanged(mSelectedNames.size());
    }

    public int getSelectedCount() {
        return mSelectedNames.size();
    }

    public List<VideoEntry> getSelectedEntries() {
        List<VideoEntry> out = new ArrayList<>();
        for (Item item : mAllItems) {
            if (mSelectedNames.contains(item.entry.getName())) {
                out.add(item.entry);
            }
        }
        return out;
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {
        final View root;
        final ImageView clipThumbnail;
        final TextView clipThumbPlaceholder;
        final TextView clipGridBadge;
        final TextView clipDurationBadge;
        final ProgressBar progressBar;
        final TextView statusText;

        public ViewHolder(View view) {
            super(view);
            root = view.findViewById(R.id.clipCardRoot);
            clipThumbnail = view.findViewById(R.id.clipThumbnail);
            clipThumbPlaceholder = view.findViewById(R.id.clipThumbPlaceholder);
            clipGridBadge = view.findViewById(R.id.clipGridBadge);
            clipDurationBadge = view.findViewById(R.id.clipDurationBadge);
            progressBar = view.findViewById(R.id.progressBar);
            statusText = view.findViewById(R.id.videoStatusText);
        }
    }

    public RawVideoAdapter(Context context, Collection<VideoEntry> entries, OnClipActionListener listener) {
        mAllItems = new ArrayList<>();
        for (VideoEntry entry : entries) {
            mAllItems.add(new Item(entry));
        }
        mItems = new ArrayList<>(mAllItems);
        mListener = listener;
        mNativeOps = new AsyncNativeCameraOps();
        mContext = context;
        setHasStableIds(true);
    }

    public void setFilter(String filterCategory) {
        mActiveFilter = filterCategory != null ? filterCategory : "ALL";
        mItems.clear();
        for (Item item : mAllItems) {
            if ("ALL".equals(mActiveFilter) || mActiveFilter.equals(item.entry.getFilterCategory())) {
                mItems.add(item);
            }
        }
        notifyDataSetChanged();
    }

    public long getFilteredTotalBytes() {
        long sum = 0L;
        for (Item item : mItems) {
            sum += item.entry.getTotalSizeBytes();
        }
        return sum;
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup viewGroup, int viewType) {
        View view = LayoutInflater.from(viewGroup.getContext())
                .inflate(R.layout.video_file_entry, viewGroup, false);
        return new ViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder viewHolder, final int position) {
        Item item = mItems.get(position);
        VideoEntry entry = item.entry;

        viewHolder.clipGridBadge.setText(entry.getGridBadgeText());
        viewHolder.clipGridBadge.setTextColor(ContextCompat.getColor(
                mContext,
                entry.isRawPhoto() || entry.isLogVideo() ? R.color.erebus_text_primary : R.color.erebus_amber
        ));

        String dur = entry.getDurationLabel();
        if (dur.isEmpty()) {
            viewHolder.clipDurationBadge.setVisibility(View.GONE);
        } else {
            viewHolder.clipDurationBadge.setText(dur);
            viewHolder.clipDurationBadge.setVisibility(View.VISIBLE);
        }

        Bitmap thumb = (item.previewImages != null && !item.previewImages.isEmpty())
                ? item.previewImages.get(0)
                : null;
        if (thumb != null) {
            viewHolder.clipThumbnail.setImageBitmap(thumb);
            viewHolder.clipThumbPlaceholder.setVisibility(View.GONE);
        } else {
            viewHolder.clipThumbnail.setImageBitmap(null);
            viewHolder.clipThumbPlaceholder.setText(entry.getFilterCategory());
            viewHolder.clipThumbPlaceholder.setVisibility(View.VISIBLE);
        }

        String statusLabel = "";
        if (item.isQueued) {
            statusLabel = item.progress >= 0
                    ? String.format(Locale.US, "%d%%", item.progress)
                    : "QUEUED";
        } else if (entry.getNumParts() > 0 && entry.getVideoUris().size() != entry.getNumParts()) {
            statusLabel = "PART MISS";
        } else if (!entry.isRawPhoto() && !entry.isLogVideo() && entry.getMetadata() != null && (entry.getFrameRate() <= 0 || entry.getNumFrames() <= 0)) {
            statusLabel = "RECOVER";
        } else if (entry.isAlreadyExported()) {
            statusLabel = "EXPORTED";
        }

        if (statusLabel.isEmpty()) {
            viewHolder.statusText.setVisibility(View.GONE);
        } else {
            viewHolder.statusText.setText(statusLabel);
            viewHolder.statusText.setVisibility(View.VISIBLE);
        }

        if (item.progress >= 0) {
            viewHolder.progressBar.setVisibility(View.VISIBLE);
            viewHolder.progressBar.setProgress(item.progress);
        } else {
            viewHolder.progressBar.setVisibility(View.GONE);
        }

        if (!item.queriedMetadata) {
            item.queriedMetadata = true;
            if (entry.isRawPhoto()) {
                loadPhotoThumbnailAsync(item);
            } else if (entry.isLogVideo()) {
                loadLogVideoMetadataAsync(item);
            } else {
                loadSidecarSummaryIfPresent(entry);
                mNativeOps.getContainerMetadata(mContext, entry, this);
                mNativeOps.generateVideoPreview(mContext, entry, 18, this);
            }
        }

        boolean isSelected = mSelectionMode && mSelectedNames.contains(entry.getName());
        viewHolder.root.setBackgroundResource(R.drawable.bg_erebus_card);
        viewHolder.root.setForeground(isSelected
                ? ContextCompat.getDrawable(mContext, R.drawable.bg_clip_selected_border)
                : null);
        float dimAlpha = (mSelectionMode && !isSelected) ? 0.45f : 1.0f;
        viewHolder.clipThumbnail.setAlpha(dimAlpha);
        viewHolder.clipThumbPlaceholder.setAlpha(dimAlpha);

        viewHolder.root.setOnClickListener(v -> {
            if (mSelectionMode) {
                toggleSelection(entry);
            } else {
                mListener.onClipClicked(entry, thumb);
            }
        });
        viewHolder.root.setOnLongClickListener(v -> {
            if (!mSelectionMode) {
                mSelectionMode = true;
                mSelectedNames.clear();
                mSelectedNames.add(entry.getName());
                notifyDataSetChanged();
                mListener.onSelectionChanged(mSelectedNames.size());
                mListener.onClipLongPressed(entry);
            } else {
                toggleSelection(entry);
            }
            return true;
        });
    }

    private void loadSidecarSummaryIfPresent(VideoEntry entry) {
        Uri sidecarUri = entry.getSidecarJsonUri();
        if (sidecarUri == null) return;
        CompletableFuture.runAsync(() -> {
            try (InputStream is = mContext.getContentResolver().openInputStream(sidecarUri)) {
                if (is == null) return;
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] tmp = new byte[2048];
                int n;
                while ((n = is.read(tmp)) > 0) buf.write(tmp, 0, n);
                JSONObject obj = new JSONObject(buf.toString(StandardCharsets.UTF_8.name()));
                long ts = obj.optLong("recordedAtMs", entry.getCreatedAt());
                String dateStr = ts > 0L ? new SimpleDateFormat("d MMM", Locale.US).format(new Date(ts)) : "";
                int iso = obj.optInt("iso", 0);
                double ang = obj.optDouble("shutterAngleDeg", 180.0);
                int wbK = obj.optInt("wbKelvin", 5600);
                StringBuilder sb = new StringBuilder();
                if (!dateStr.isEmpty()) sb.append("Recorded ").append(dateStr);
                if (iso > 0) sb.append(sb.length() > 0 ? " · " : "").append("EI ").append(iso);
                if (ang > 0.0) sb.append(sb.length() > 0 ? " · " : "").append(String.format(Locale.US, "%.0f°", ang));
                if (wbK > 0) sb.append(sb.length() > 0 ? " · " : "").append(wbK).append("K");
                String res = sb.toString();
                if (!res.isEmpty()) {
                    entry.setCaptureDetailsSummary(res);
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void loadPhotoThumbnailAsync(Item item) {
        VideoEntry entry = item.entry;
        CompletableFuture.runAsync(() -> {
            Bitmap thumb = null;
            Uri photoUri = entry.getCompanionPreviewUri() != null
                    ? entry.getCompanionPreviewUri()
                    : (entry.getVideoUris().isEmpty() ? null : entry.getVideoUris().iterator().next());
            if (photoUri != null) {
                int exifOrient = ExifInterface.ORIENTATION_NORMAL;
                try (InputStream exifIs = mContext.getContentResolver().openInputStream(photoUri)) {
                    if (exifIs != null) {
                        ExifInterface exif = new ExifInterface(exifIs);
                        exifOrient = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                    }
                } catch (Exception ignored) {
                }
                try (InputStream is = mContext.getContentResolver().openInputStream(photoUri)) {
                    if (is != null) {
                        BitmapFactory.Options opts = new BitmapFactory.Options();
                        opts.inSampleSize = 4;
                        thumb = BitmapFactory.decodeStream(is, null, opts);
                        if (thumb != null) {
                            int deg = 0;
                            if (exifOrient == ExifInterface.ORIENTATION_ROTATE_90) deg = 90;
                            else if (exifOrient == ExifInterface.ORIENTATION_ROTATE_180) deg = 180;
                            else if (exifOrient == ExifInterface.ORIENTATION_ROTATE_270) deg = 270;
                            if (deg != 0) {
                                Matrix m = new Matrix();
                                m.postRotate(deg);
                                Bitmap rotated = Bitmap.createBitmap(thumb, 0, 0, thumb.getWidth(), thumb.getHeight(), m, true);
                                if (rotated != thumb) {
                                    thumb.recycle();
                                    thumb = rotated;
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            final Bitmap fThumb = thumb;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (fThumb != null) {
                    item.previewImages = Collections.singletonList(fThumb);
                }
                int idx = mItems.indexOf(item);
                if (idx >= 0) notifyItemChanged(idx);
                mListener.onMetadataOrPreviewUpdated(entry, fThumb, item.isQueued, item.progress);
            });
        });
    }

    private void loadLogVideoMetadataAsync(Item item) {
        VideoEntry entry = item.entry;
        CompletableFuture.runAsync(() -> {
            String curveLabel = "LOG";
            String codecLabel = "MP4";
            String colorNote = "Sidecar metadata";
            boolean isNormalMode = entry.getName() != null
                    && entry.getName().toUpperCase(Locale.US).contains("_NORMAL");
            int width = 0;
            int height = 0;
            float fps = 0f;
            int bitDepth = 8;
            float durationMs = 0f;
            String summary = null;
            Bitmap thumb = null;

            Uri sidecarUri = entry.getSidecarJsonUri();
            if (sidecarUri != null) {
                try (InputStream is = mContext.getContentResolver().openInputStream(sidecarUri)) {
                    if (is != null) {
                        ByteArrayOutputStream buf = new ByteArrayOutputStream();
                        byte[] tmp = new byte[2048];
                        int n;
                        while ((n = is.read(tmp)) > 0) buf.write(tmp, 0, n);
                        JSONObject obj = new JSONObject(buf.toString(StandardCharsets.UTF_8.name()));
                        String modeStr = obj.optString("mode", "");
                        if ("NORMAL".equalsIgnoreCase(modeStr) || "APPLE".equalsIgnoreCase(modeStr)) {
                            isNormalMode = true;
                        }
                        curveLabel = obj.optString("logCurveLabel", curveLabel);
                        bitDepth = obj.optInt("bitDepth", 8);
                        String mime = obj.optString("codecMime", "");
                        codecLabel = mime.contains("hevc") ? ("HEVC " + bitDepth + "-bit") : ("H.264 " + bitDepth + "-bit");
                        colorNote = obj.optString("claimedColorTransfer", colorNote);
                        width = obj.optInt("width", 0);
                        height = obj.optInt("height", 0);
                        fps = (float) obj.optDouble("nominalFps", 0.0);
                        long ts = obj.optLong("recordedAtMs", entry.getCreatedAt());
                        String dateStr = ts > 0L ? new SimpleDateFormat("d MMM", Locale.US).format(new Date(ts)) : "";
                        int iso = obj.optInt("iso", 0);
                        double ang = obj.optDouble("shutterAngleDeg", 180.0);
                        int wbK = obj.optInt("wbKelvin", 5600);
                        summary = String.format(Locale.US, "Recorded %s · EI %d · %.0f° · %dK", dateStr, iso, ang, wbK);
                    }
                } catch (Exception ignored) {
                }
            }

            Uri videoUri = entry.getVideoUris().isEmpty() ? null : entry.getVideoUris().iterator().next();
            if (videoUri != null) {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(mContext, videoUri);
                    String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (durStr != null) durationMs = Float.parseFloat(durStr);
                    if (width <= 0) {
                        String wStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                        if (wStr != null) width = Integer.parseInt(wStr);
                    }
                    if (height <= 0) {
                        String hStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                        if (hStr != null) height = Integer.parseInt(hStr);
                    }
                    thumb = mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                } catch (Exception ignored) {
                } finally {
                    try { mmr.release(); } catch (Exception ignored) {}
                }
            }

            final String fCurve = curveLabel;
            final String fCodec = codecLabel;
            final String fNote = colorNote;
            final float fDur = durationMs;
            final int fW = width;
            final int fH = height;
            final float fFps = fps;
            final int fBits = bitDepth;
            final Bitmap fThumb = thumb;
            final boolean fNormal = isNormalMode;
            final String fSummary = summary;

            new Handler(Looper.getMainLooper()).post(() -> {
                entry.setLogVideoInfo(fCurve, fCodec, fNote, fDur, fW, fH, fFps, fBits);
                if (fNormal) entry.setIsNormalVideo(true);
                if (fSummary != null) entry.setCaptureDetailsSummary(fSummary);
                if (fThumb != null) item.previewImages = Collections.singletonList(fThumb);
                int idx = mItems.indexOf(item);
                if (idx >= 0) notifyItemChanged(idx);
                mListener.onMetadataOrPreviewUpdated(entry, fThumb, item.isQueued, item.progress);
            });
        });
    }

    @Override
    public int getItemCount() {
        return mItems.size();
    }

    @Override
    public long getItemId(int position) {
        return mItems.get(position).entry.getName().hashCode();
    }

    public int remove(String name) {
        for (int i = 0; i < mAllItems.size(); i++) {
            if (mAllItems.get(i).entry.getName().equals(name)) {
                mAllItems.remove(i);
                break;
            }
        }
        for (int i = 0; i < mItems.size(); i++) {
            if (mItems.get(i).entry.getName().equals(name)) {
                mItems.remove(i);
                notifyItemRemoved(i);
                break;
            }
        }
        return mItems.size();
    }

    public boolean isValid(String name) {
        if (name == null) return false;
        for (Item item : mAllItems) {
            if (item.entry.getName().equals(name)) return true;
        }
        return false;
    }

    public VideoEntry getItemFromName(String name) {
        if (name == null) return null;
        for (Item item : mAllItems) {
            if (item.entry.getName().equals(name)) return item.entry;
        }
        return null;
    }

    public List<Bitmap> getPreviewFramesForName(String name) {
        if (name == null) return Collections.emptyList();
        for (Item item : mAllItems) {
            if (item.entry.getName().equals(name) && item.previewImages != null) {
                return item.previewImages;
            }
        }
        return Collections.emptyList();
    }

    public Bitmap getThumbnailForName(String name) {
        List<Bitmap> frames = getPreviewFramesForName(name);
        return frames.isEmpty() ? null : frames.get(0);
    }

    public boolean isQueued(VideoEntry entry) {
        if (entry == null) return false;
        for (Item item : mAllItems) {
            if (item.entry.getName().equals(entry.getName())) return item.isQueued;
        }
        return false;
    }

    public int getProgress(VideoEntry entry) {
        if (entry == null) return -1;
        for (Item item : mAllItems) {
            if (item.entry.getName().equals(entry.getName())) return item.progress;
        }
        return -1;
    }

    public List<VideoEntry> getItems() {
        return mItems.stream().map(e -> e.entry).collect(Collectors.toList());
    }

    public void update(String name, Boolean optionalIsQueued, Boolean optionalIsExported, int progress) {
        if (name == null) return;
        for (Item item : mAllItems) {
            if (item.entry.getName().equals(name)) {
                if (optionalIsQueued != null) item.isQueued = optionalIsQueued;
                if (optionalIsExported != null) item.entry.setAlreadyExported(optionalIsExported);
                item.progress = progress;
                int visibleIdx = mItems.indexOf(item);
                if (visibleIdx >= 0) notifyItemChanged(visibleIdx);
                Bitmap thumb = (item.previewImages != null && !item.previewImages.isEmpty())
                        ? item.previewImages.get(0) : null;
                mListener.onMetadataOrPreviewUpdated(item.entry, thumb, item.isQueued, item.progress);
                break;
            }
        }
    }

    @Override
    public void onContainerMetadataAvailable(String name, ContainerMetadata metadata) {
        for (Item item : mAllItems) {
            if (item.entry.getName().equals(name)) {
                item.entry.setMetadata(metadata);
                int visibleIdx = mItems.indexOf(item);
                if (visibleIdx >= 0) notifyItemChanged(visibleIdx);
                Bitmap thumb = (item.previewImages != null && !item.previewImages.isEmpty())
                        ? item.previewImages.get(0) : null;
                mListener.onMetadataOrPreviewUpdated(item.entry, thumb, item.isQueued, item.progress);
                break;
            }
        }
    }

    @Override
    public void onContainerGeneratedPreviews(String name, List<Bitmap> previewImages) {
        for (Item item : mAllItems) {
            if (item.entry.getName().equals(name)) {
                item.previewImages = previewImages;
                int visibleIdx = mItems.indexOf(item);
                if (visibleIdx >= 0) notifyItemChanged(visibleIdx);
                Bitmap thumb = (previewImages != null && !previewImages.isEmpty())
                        ? previewImages.get(0) : null;
                mListener.onMetadataOrPreviewUpdated(item.entry, thumb, item.isQueued, item.progress);
                break;
            }
        }
    }
}
