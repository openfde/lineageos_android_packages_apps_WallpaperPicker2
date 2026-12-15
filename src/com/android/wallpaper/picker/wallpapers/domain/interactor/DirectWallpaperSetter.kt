/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.wallpaper.picker.wallpapers.domain.interactor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.android.wallpaper.R
import com.android.wallpaper.asset.Asset
import com.android.wallpaper.module.logging.UserEventLogger
import com.android.wallpaper.picker.customization.shared.model.WallpaperDestination
import com.android.wallpaper.picker.data.WallpaperModel
import com.android.wallpaper.picker.data.WallpaperModel.LiveWallpaperModel
import com.android.wallpaper.picker.data.WallpaperModel.StaticWallpaperModel
import com.android.wallpaper.picker.di.modules.BackgroundDispatcher
import com.android.wallpaper.picker.preview.domain.interactor.WallpaperPreviewInteractor
import com.android.wallpaper.picker.wallpapers.data.repository.CategoryWallpapersRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ActivityRetainedScoped
import javax.inject.Inject
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Sets a [WallpaperModel] directly as the wallpaper, without launching the wallpaper preview
 * activity.
 *
 * The (potentially expensive) bitmap decoding and wallpaper applying are performed asynchronously on
 * the injected background scope so the caller's UI stays responsive. On success the "set" toast and
 * a cache invalidation are handled here; an optional [onSuccess] callback (invoked on the main
 * thread) lets callers react, e.g. to leave the current screen, without duplicating the core logic.
 */
@ActivityRetainedScoped
class DirectWallpaperSetter
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val wallpaperPreviewInteractor: WallpaperPreviewInteractor,
    private val categoryWallpapersRepository: CategoryWallpapersRepository,
    @BackgroundDispatcher private val backgroundScope: CoroutineScope,
) {

    // True while a wallpaper is being set, to avoid queuing concurrent set operations when the user
    // taps several items in a row.
    @Volatile private var isSettingWallpaper = false

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Sets [wallpaperModel] on both the home and lock screens.
     *
     * @param setWallpaperEntryPoint logging entry point for the set operation.
     * @param onSuccess optional callback invoked on the main thread after a successful set.
     */
    fun setWallpaper(
        wallpaperModel: WallpaperModel,
        @UserEventLogger.SetWallpaperEntryPoint setWallpaperEntryPoint: Int,
        onSuccess: (() -> Unit)? = null,
    ) {
        if (isSettingWallpaper) {
            return
        }
        isSettingWallpaper = true
        backgroundScope.launch {
            try {
                when (wallpaperModel) {
                    is StaticWallpaperModel -> {
                        val asset = wallpaperModel.staticWallpaperData.asset
                        val dimensions = asset.decodeRawDimensionsToPoint()
                        val bitmap = dimensions?.let { asset.decodeBitmapToBitmap(it) }
                        if (dimensions != null && bitmap != null) {
                            wallpaperPreviewInteractor.setStaticWallpaper(
                                setWallpaperEntryPoint = setWallpaperEntryPoint,
                                destination = WallpaperDestination.BOTH,
                                wallpaperModel = wallpaperModel,
                                bitmap = bitmap,
                                wallpaperSize = dimensions,
                                asset = asset,
                            )
                            notifyWallpaperSet(wallpaperModel)
                            postSuccess(onSuccess)
                        } else {
                            Log.w(TAG, "Failed to decode wallpaper asset for direct set.")
                            postError()
                        }
                    }

                    is LiveWallpaperModel -> {
                        wallpaperPreviewInteractor.setLiveWallpaper(
                            setWallpaperEntryPoint = setWallpaperEntryPoint,
                            destination = WallpaperDestination.BOTH,
                            wallpaperModel = wallpaperModel,
                        )
                        notifyWallpaperSet(wallpaperModel)
                        postSuccess(onSuccess)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to set wallpaper directly.", e)
                postError()
            } finally {
                isSettingWallpaper = false
            }
        }
    }

    private fun notifyWallpaperSet(wallpaperModel: WallpaperModel) {
        // Invalidate the cache so the applied state / thumbnail is refreshed for the category.
        categoryWallpapersRepository.invalidateCache(
            wallpaperModel.commonWallpaperData.id.collectionId
        )
        mainHandler.post {
            Toast.makeText(context, R.string.wallpaper_set_successfully_message, Toast.LENGTH_SHORT)
                .show()
        }
    }

    private fun postError() {
        mainHandler.post {
            Toast.makeText(context, R.string.set_wallpaper_error_message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun postSuccess(onSuccess: (() -> Unit)?) {
        if (onSuccess != null) {
            mainHandler.post(onSuccess)
        }
    }

    // TODO(b/296288298) Create a util class for Bitmap and Asset decode.
    private suspend fun Asset.decodeRawDimensionsToPoint(): Point? =
        suspendCancellableCoroutine { k: CancellableContinuation<Point?> ->
            val callback = Asset.DimensionsReceiver { k.resumeWith(Result.success(it)) }
            decodeRawDimensions(null, callback)
        }

    // TODO(b/296288298) Create a util class functions for Bitmap and Asset.
    private suspend fun Asset.decodeBitmapToBitmap(dimensions: Point): Bitmap? =
        suspendCancellableCoroutine { k: CancellableContinuation<Bitmap?> ->
            val callback = Asset.BitmapReceiver { k.resumeWith(Result.success(it)) }
            decodeBitmap(dimensions.x, dimensions.y, /* hardwareBitmapAllowed= */ false, callback)
        }

    companion object {
        private const val TAG = "DirectWallpaperSetter"
    }
}
