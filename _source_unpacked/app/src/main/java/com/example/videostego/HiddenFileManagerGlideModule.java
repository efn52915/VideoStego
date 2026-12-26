package com.example.videostego;

import android.content.Context;

import com.bumptech.glide.annotation.GlideModule;
import com.bumptech.glide.module.AppGlideModule;

/**
 * Tuned Glide defaults for a local-file manager.
 *
 * <p>Most thumbnails are local files or SAF content URIs. Prefer Android 10+'s
 * ImageDecoder and file-descriptor path to avoid copying large media streams
 * into Java heap buffers. Stream sources retain BitmapFactory fallback to keep
 * memory use bounded for providers that only expose InputStreams.
 *
 * <p>Glide is pinned to 4.x in this project; the Glide 5-only builder options
 * (setPrioritizeFileDescriptorOverInputStream, setUseBitmapFactoryForInputStreamsWithImageDecoder,
 * setRespectExifOrientationInImageDecoder, setBypassResourceDiskCacheForHardwareBitmaps,
 * experimentalSetEnableTrimMemoryOnUiHidden) do not exist on the Glide 4 builder.
 */
@GlideModule
public final class HiddenFileManagerGlideModule extends AppGlideModule {
    @Override
    public boolean isManifestParsingEnabled() {
        return true;
    }
}
