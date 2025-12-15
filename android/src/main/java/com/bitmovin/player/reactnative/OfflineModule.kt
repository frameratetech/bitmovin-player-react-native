package com.bitmovin.player.reactnative

import com.bitmovin.player.api.offline.options.OfflineOptionEntryState
import com.bitmovin.player.reactnative.converter.toSourceConfig
import com.bitmovin.player.reactnative.extensions.drmModule
import com.bitmovin.player.reactnative.extensions.getIntOrNull
import com.bitmovin.player.reactnative.extensions.getStringArray
import com.bitmovin.player.reactnative.offline.OfflineContentManagerBridge
import com.bitmovin.player.reactnative.offline.OfflineDownloadRequest
import com.facebook.react.bridge.*
import com.facebook.react.module.annotations.ReactModule
import android.os.Environment
import android.util.Log
import java.io.File
import java.security.InvalidParameterException

private const val OFFLINE_MODULE = "BitmovinOfflineModule"
private const val TAG = "BitmovinOfflineModule"

@ReactModule(name = OFFLINE_MODULE)
class OfflineModule(context: ReactApplicationContext) : BitmovinBaseModule(context) {

    /**
     * In-memory mapping from `nativeId`s to `OfflineManager` instances.
     */
    private val offlineContentManagerBridges: Registry<OfflineContentManagerBridge> = mutableMapOf()

    /**
     * JS exported module name.
     */
    override fun getName() = OFFLINE_MODULE

    /**
     * Get the external SD card storage path for offline content.
     * This follows the pattern used by Smart On Demand for institutional environments.
     */
    private fun getExternalStoragePath(): String {
        return try {
            // Method 1: Try to find external storage using getExternalFilesDirs
            val externalDirs = context.getExternalFilesDirs(null)
            var sdAppDir: File? = null
            
            for (dir in externalDirs) {
                if (dir != null && !Environment.isExternalStorageEmulated(dir)) {
                    sdAppDir = dir
                    break
                }
            }
            
            if (sdAppDir != null) {
                // Use the app-specific directory on SD card for offline content
                val offlineDir = File(sdAppDir, "bitmovin_offline_content")
                if (!offlineDir.exists()) {
                    val created = offlineDir.mkdirs()
                    Log.d(TAG, "Created external storage directory: ${offlineDir.absolutePath}, success: $created")
                }
                Log.d(TAG, "Using external storage path (method 1): ${offlineDir.absolutePath}")
                return offlineDir.absolutePath
            }
            
            // Method 2: Use the simple /sdcard/Android/data/{package}/files approach
            val packageName = context.packageName
            val sdCardPath = "/sdcard/Android/data/$packageName/files/bitmovin_offline_content"
            
            val sdCardDir = File(sdCardPath)
            if (!sdCardDir.exists()) {
                val created = sdCardDir.mkdirs()
                Log.d(TAG, "Created SD card directory: $sdCardPath, success: $created")
            }
            
            Log.d(TAG, "Using external storage path (method 2): $sdCardPath")
            return sdCardPath
            
        } catch (e: Exception) {
            Log.w(TAG, "Failed to create external storage path, falling back to internal cache", e)
            // Fallback to internal storage with subdirectory
            val fallbackPath = File(context.cacheDir, "bitmovin_offline_content")
            if (!fallbackPath.exists()) {
                fallbackPath.mkdirs()
            }
            Log.d(TAG, "Using fallback internal path: ${fallbackPath.absolutePath}")
            return fallbackPath.absolutePath
        }
    }

    /**
     * Fetches the `OfflineManager` instance associated with `nativeId` from the internal offline managers.
     */
    fun getOfflineContentManagerBridgeOrNull(
        nativeId: NativeId,
    ): OfflineContentManagerBridge? = offlineContentManagerBridges[nativeId]

    private fun RejectPromiseOnExceptionBlock.getOfflineContentManagerBridge(
        nativeId: NativeId,
    ): OfflineContentManagerBridge = offlineContentManagerBridges[nativeId]
        ?: throw IllegalArgumentException("No offline content manager bridge for id $nativeId")

    /**
     * Callback when a new NativeEventEmitter is created from the Typescript layer.
     */
    @ReactMethod
    fun addListener(eventName: String?) {
        // NO-OP
    }

    /**
     * Callback when a NativeEventEmitter is removed from the Typescript layer.
     */
    @ReactMethod
    fun removeListeners(count: Int?) {
        // NO-OP
    }

    /**
     * Creates a new `OfflineManager` instance inside the internal offline managers using the provided `config` object.
     * @param config `ReadableMap` object received from JS.  Should contain a sourceConfig and location.
     */
    @ReactMethod
    fun initWithConfig(nativeId: NativeId, config: ReadableMap?, drmNativeId: NativeId?, promise: Promise) {
        promise.unit.resolveOnUiThread {
            if (offlineContentManagerBridges.containsKey(nativeId)) {
                throw InvalidParameterException("content manager bridge id already exists: $nativeId")
            }
            val identifier = config?.getString("identifier")
                ?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("invalid identifier")

            val sourceConfig = config.getMap("sourceConfig")?.toSourceConfig()
                ?: throw IllegalArgumentException("Invalid source config")

            sourceConfig.drmConfig = context.drmModule?.getConfig(drmNativeId)

            // Use external storage path instead of internal cache
            val storagePath = getExternalStoragePath()
            Log.d(TAG, "Initializing offline content manager with storage path: $storagePath")

            offlineContentManagerBridges[nativeId] = OfflineContentManagerBridge(
                nativeId,
                context,
                identifier,
                sourceConfig,
                storagePath, // Changed from context.cacheDir.path to external SD card path
            )
        }
    }

    @ReactMethod
    fun getState(nativeId: NativeId, promise: Promise) {
        promise.string.resolveWithBridge(nativeId) {
            state.name
        }
    }

    /**
     * Starts the `OfflineContentManager`'s asynchronous process of fetching the `OfflineContentOptions`.
     * When the options are loaded a device event will be fired where the event type is `BitmovinOfflineEvent` and the data has an event type of `onOptionsAvailable`.
     * @param nativeId Target offline manager.
     */
    @ReactMethod
    fun getOptions(nativeId: NativeId, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            getOptions()
        }
    }

    /**
     * Enqueues downloads according to the `OfflineDownloadRequest`.
     * The promise will reject in the event of null or invalid request parameters.
     * The promise will reject an `IllegalOperationException` when selecting an `OfflineOptionEntry` to download that is not compatible with the current state.
     * @param nativeId Target offline manager.
     * @param request `ReadableMap` that contains the `OfflineManager.OfflineOptionType`, id, and `OfflineOptionEntryAction` necessary to set the new action.
     */
    @ReactMethod
    fun download(nativeId: NativeId, request: ReadableMap, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            when (state) {
                OfflineOptionEntryState.Downloaded -> throw IllegalStateException("Download already completed")
                OfflineOptionEntryState.Downloading, OfflineOptionEntryState.Failed -> throw IllegalStateException(
                    "Download already in progress",
                )
                OfflineOptionEntryState.Suspended -> throw IllegalStateException("Download is suspended")
                else -> {}
            }
            val minimumBitRate = request.getIntOrNull("minimumBitrate")?.also {
                if (it < 0) throw IllegalArgumentException("Invalid download request")
            }
            val audioOptionIds = request.getStringArray("audioOptionIds")?.filterNotNull()
            val textOptionIds = request.getStringArray("textOptionIds")?.filterNotNull()

            process(OfflineDownloadRequest(minimumBitRate, audioOptionIds, textOptionIds))
        }
    }

    /**
     * Resumes all suspended actions.
     * @param nativeId Target offline manager.
     */
    @ReactMethod
    fun resume(nativeId: NativeId, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            resume()
        }
    }

    /**
     * Suspends all active actions.
     * @param nativeId Target offline manager.
     */
    @ReactMethod
    fun suspend(nativeId: NativeId, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            suspend()
        }
    }

    /**
     * Cancels and deletes the current download.
     * @param nativeId Target offline manager.
     */
    @ReactMethod
    fun cancelDownload(nativeId: NativeId, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            cancelDownload()
        }
    }

    /**
     * Resolve `nativeId`'s current `usedStorage`.
     * @param nativeId Target offline manager.
     */
    @ReactMethod
    fun usedStorage(nativeId: NativeId, promise: Promise) {
        promise.double.resolveWithBridge(nativeId) {
            offlineContentManager.usedStorage.toDouble()
        }
    }

    /**
     * Deletes everything related to the related content ID.
     * @param nativeId Target offline manager.
     */
    @ReactMethod
    fun deleteAll(nativeId: NativeId, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            deleteAll()
        }
    }

    /**
     * Downloads the offline license.
     * When finished successfully a device event will be fired where the event type is `BitmovinOfflineEvent` and the data has an event type of `onDrmLicenseUpdated`.
     * Errors are transmitted by a device event will be fired where the event type is `BitmovinOfflineEvent` and the data has an event type of `onError`.
     * @param nativeId Target offline manager.
     */
    @ReactMethod
    fun downloadLicense(nativeId: NativeId, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            downloadLicense()
        }
    }

    /**
     * Releases the currently held offline license.
     * When finished successfully a device event will be fired where the event type is `BitmovinOfflineEvent` and the data has an event type of `onDrmLicenseUpdated`.
     * Errors are transmitted by a device event will be fired where the event type is `BitmovinOfflineEvent` and the data has an event type of `onError`.
     * @param nativeId Target offline manager.
     */
    @ReactMethod
    fun releaseLicense(nativeId: NativeId, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            releaseLicense()
        }
    }

    /**
     * Renews the already downloaded DRM license.
     * When finished successfully a device event will be fired where the event type is `BitmovinOfflineEvent` and the data has an event type of `onDrmLicenseUpdated`.
     * Errors are transmitted by a device event will be fired where the event type is `BitmovinOfflineEvent` and the data has an event type of `onError`.
     * @param nativeId Target offline manager.
     */
    @ReactMethod
    fun renewOfflineLicense(nativeId: NativeId, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            renewOfflineLicense()
        }
    }

    /**
     * Call `.release()` on `nativeId`'s offline manager.
     * IMPORTANT: Call this when the component, in which it was created, is destroyed.
     * The `OfflineManager` should not be used after calling this method.
     * @param nativeId Target player Id.
     */
    @ReactMethod
    fun release(nativeId: NativeId, promise: Promise) {
        promise.unit.resolveWithBridge(nativeId) {
            release()
            offlineContentManagerBridges.remove(nativeId)
        }
    }

    private inline fun <T> TPromise<T>.resolveWithBridge(
        nativeId: NativeId,
        crossinline block: OfflineContentManagerBridge.() -> T,
    ) {
        resolveOnCurrentThread {
            getOfflineContentManagerBridge(nativeId).block()
        }
    }
}