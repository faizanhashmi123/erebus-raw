package com.erebus.raw.processor;


public interface NativeProcessorProgressListener {
    String onPreviewSaved(String outputPath);
    boolean onProgressUpdate(int progress);
    void onCompleted();
    void onError(String error);
}
