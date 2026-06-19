package com.syncthing.livephoto.picker.services

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import com.syncthing.livephoto.picker.utils.LivePhotoPacker
import com.syncthing.livephoto.picker.observers.SyncthingBufferObserver
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Background Sync Service implementing a pairing engine for Syncthing transfers.
 * It monitors the Syncthing sync buffer folder AND the DCIM output folder for real-time assembly.
 * Automatically handles side-by-side matches (uncombined images & videos) seamlessly!
 */
class LivePhotoSyncService : Service() {
    private val TAG = "LivePhotoSync"
    private val ACTION_STOP_SERVICE = "com.syncthing.livephoto.picker.ACTION_STOP_SERVICE"
    private val serviceScope = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var isRunning = false
    private var bufferObserver: SyncthingBufferObserver? = null

    // Default directories for Syncthing Incoming Buffer & Google Photos DCIM output
    private val incomingDir = File(Environment.getExternalStorageDirectory(), "Syncthing/Incoming")
    private val dcimDir = File(Environment.getExternalStorageDirectory(), "DCIM/Camera")
    private val dcimParentDir = File(Environment.getExternalStorageDirectory(), "DCIM")

    private val scanRunnable = object : Runnable {
        override fun run() {
            if (isRunning) {
                // Execute disk I/O strictly in background thread to prevent freeze or ANR
                serviceScope.execute {
                    processIncomingFiles()
                    processDcimFiles()
                }
                // Re-poll every 15 seconds as a bulletproof backup to FileObserver
                handler.postDelayed(this, 15000)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(101, createNotification("Running background Live Photo assembler..."))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!isRunning) {
            isRunning = true
            serviceScope.execute {
                setupFolders()

                // Initialize block-level real-time file system listener
                bufferObserver = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    SyncthingBufferObserver(incomingDir) {
                        serviceScope.execute {
                            processIncomingFiles()
                            processDcimFiles()
                        }
                    }
                } else {
                    SyncthingBufferObserver(incomingDir.absolutePath) {
                        serviceScope.execute {
                            processIncomingFiles()
                            processDcimFiles()
                        }
                    }
                }
                bufferObserver?.startWatching()
                Log.d(TAG, "FileObserver successfully attached and started watching: ${incomingDir.absolutePath}")

                handler.post(scanRunnable)
            }
        }
        return START_STICKY
    }

    private fun setupFolders() {
        if (!incomingDir.exists()) incomingDir.mkdirs()
        if (!dcimDir.exists()) dcimDir.mkdirs()
        if (!dcimParentDir.exists()) dcimParentDir.mkdirs()
    }

    private fun getAllDirectoriesRecursively(root: File): List<File> {
        val directories = mutableListOf<File>()
        if (root.exists() && root.isDirectory) {
            directories.add(root)
            val files = root.listFiles()
            if (files != null) {
                for (file in files) {
                    if (file.isDirectory && !file.name.startsWith(".")) {
                        directories.addAll(getAllDirectoriesRecursively(file))
                    }
                }
            }
        }
        return directories
    }

    /**
     * Scan and Pair HEIC/JPEG and MOV/MP4 matching titles inside Syncthing/Incoming
     * Keeps track of timestamps and preserves EXIF data perfectly during conversion.
     */
    @Synchronized
    fun processIncomingFiles(): String {
        val resultLog = StringBuilder()
        Log.d(TAG, "Scanning for pending image + video matches in buffer...")
        resultLog.append("Scanning Syncthing/Incoming buffer folder...\n")

        val files = incomingDir.listFiles() ?: run {
            resultLog.append("Could not read Incoming directory! Check permissions.\n")
            return resultLog.toString()
        }

        // Filter out intermediate temporary Syncthing file downloads (.tmp or .syncthing prefixes)
        val validFiles = files.filter { !it.name.startsWith(".syncthing") && !it.name.endsWith(".tmp") }
        resultLog.append("Found ${validFiles.size} total valid files in buffer.\n")

        // Separate files into images (HEIC / JPEG) and video components (MOV / MP4)
        val imageExtensions = listOf("heic", "heif", "jpg", "jpeg")
        val videoExtensions = listOf("mov", "mp4")

        val images = validFiles.filter { it.extension.lowercase(Locale.ROOT) in imageExtensions }
        val videos = validFiles.filter { it.extension.lowercase(Locale.ROOT) in videoExtensions }

        val totalImages = images.size
        var currentImageIndex = 0
        var pairedCount = 0

        // Core pairing matcher loop
        for (imageFile in images) {
            currentImageIndex++
            val baseName = imageFile.nameWithoutExtension

            // Search for matching video filename
            val matchingVideo = videos.find { it.nameWithoutExtension.equals(baseName, ignoreCase = true) }

            if (matchingVideo != null && matchingVideo.exists() && imageFile.exists()) {
                Log.i(TAG, "Found paired Live Photo sequence in buffer: ${imageFile.name} + ${matchingVideo.name}")
                resultLog.append("Found pair: ${imageFile.name} + ${matchingVideo.name}\n")

                try {
                    updateNotificationProgress(imageFile.name, 20, currentImageIndex, totalImages)
                    // Match original extension of image (heic/heif/jpg/jpeg) instead of default hardcoded .jpg!
                    val extension = imageFile.extension.lowercase(Locale.ROOT)
                    val resultFile = File(dcimDir, "${baseName}.${extension}")

                    updateNotificationProgress(imageFile.name, 50, currentImageIndex, totalImages)
                    // Call the byte packer (preserves EXIF timestamps and metadata)
                    val success = LivePhotoPacker.assemble(imageFile, matchingVideo, resultFile, this)

                    updateNotificationProgress(imageFile.name, 90, currentImageIndex, totalImages)
                    if (success) {
                        Log.i(TAG, "Successfully assembled and exported Live Photo: ${resultFile.absolutePath}")
                        resultLog.append("Successfully compiled: ${resultFile.name}\n")

                        // Clean up input files inside the Syncthing sync buffer
                        imageFile.delete()
                        matchingVideo.delete()

                        // Notify Android Media Scanner so it instantly renders in Google Photos app
                        triggerMediaScanner(resultFile)
                        pairedCount++
                    } else {
                        resultLog.append("Assembly failed for ${baseName}\n")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed creating Live Photo for $baseName", e)
                    resultLog.append("Error processing ${baseName}: ${e.message}\n")
                }
            } else {
                // No video paired. If the file has been in the buffer for > 5 mins, sync as-is
                val ageMs = System.currentTimeMillis() - imageFile.lastModified()
                if (ageMs > 300_000) {
                    updateNotificationProgress(imageFile.name, 50, currentImageIndex, totalImages)
                    val staticDest = File(dcimDir, imageFile.name)
                    if (imageFile.renameTo(staticDest)) {
                        Log.i(TAG, "Synced static image as-is (No motion segment): ${staticDest.name}")
                        resultLog.append("Buffer age limit reached. Moved static image: ${staticDest.name}\n")
                        triggerMediaScanner(staticDest)
                    }
                }
            }
        }

        // Process leftover orphaned videos that have expired pairing limits
        for (videoFile in videos) {
            val ageMs = System.currentTimeMillis() - videoFile.lastModified()
            if (ageMs > 300_000) {
                val staticDest = File(dcimDir, videoFile.name)
                if (videoFile.renameTo(staticDest)) {
                    Log.i(TAG, "Synced standalone video as-is (No counterpart image): ${staticDest.name}")
                    resultLog.append("Buffer age limit reached. Moved static video: ${staticDest.name}\n")
                    triggerMediaScanner(staticDest)
                }
            }
        }

        if (pairedCount > 0) {
            showSuccessNotification("Syncthing Incoming: Successfully paired $pairedCount photos.")
        }
        resetNotification("Running background Live Photo assembler...")

        resultLog.append("Buffer scan complete. Newly paired matches: $pairedCount\n")
        return resultLog.toString()
    }

    /**
     * Scan the DCIM/Camera directory itself.
     * In case Syncthing synchronized files directly to the DCIM/Camera directory (side-by-side files), both HEIC/JPG images
     * and MOV/MP4 videos will sit side-by-side. This loop sweeps and combines them in-place, deleting the orphaned video.
     */
    @Synchronized
    fun processDcimFiles(): String {
        val resultLog = StringBuilder()
        Log.d(TAG, "Scanning DCIM folder recursively for unpaired duplicate pairs...")
        resultLog.append("Scanning DCIM folders recursively...\n")

        if (!dcimParentDir.exists()) {
            resultLog.append("Error: parent DCIM directory is missing or un-mounted.\n")
            return resultLog.toString()
        }

        val scanDirs = getAllDirectoriesRecursively(dcimParentDir)
        var totalCleanedCount = 0

        resultLog.append("Found ${scanDirs.size} subdirectories to audit...\n")

        for (targetDir in scanDirs) {
            val files = targetDir.listFiles() ?: continue
            val validFiles = files.filter { !it.name.startsWith(".") && it.isFile }

            val imageExtensions = listOf("heic", "heif", "jpg", "jpeg")
            val videoExtensions = listOf("mov", "mp4")

            val images = validFiles.filter { it.extension.lowercase(Locale.ROOT) in imageExtensions }
            val videos = validFiles.filter { it.extension.lowercase(Locale.ROOT) in videoExtensions }

            if (images.isNotEmpty() || videos.isNotEmpty()) {
                val relPath = targetDir.absolutePath.replace(dcimParentDir.absolutePath, "DCIM")
                resultLog.append(" -> Checking ${relPath}: ${images.size} images, ${videos.size} videos...\n")
            }

            val totalImages = images.size
            var currentImageIndex = 0

            for (imageFile in images) {
                currentImageIndex++
                val baseName = imageFile.nameWithoutExtension
                val matchingVideo = videos.find { it.nameWithoutExtension.equals(baseName, ignoreCase = true) }

                if (matchingVideo != null && matchingVideo.exists() && imageFile.exists()) {
                    Log.d(TAG, "Found duplicate side-by-side files in ${targetDir.name}: ${imageFile.name} + ${matchingVideo.name}")
                    resultLog.append("Found pair match: ${imageFile.name} + ${matchingVideo.name} inside ${targetDir.name}\n")

                    try {
                        updateNotificationProgress(imageFile.name, 25, currentImageIndex, totalImages)
                        val extension = imageFile.extension.lowercase(Locale.ROOT)
                        val tempFile = File(targetDir, "${baseName}_temp.${extension}")

                        updateNotificationProgress(imageFile.name, 55, currentImageIndex, totalImages)
                        // Run packer
                        val success = LivePhotoPacker.assemble(imageFile, matchingVideo, tempFile, this)

                        updateNotificationProgress(imageFile.name, 85, currentImageIndex, totalImages)
                        if (success) {
                            // Delete original image and video
                            val originalPath = imageFile.absolutePath
                            imageFile.delete()
                            matchingVideo.delete()

                            // Rename temp file to original image name
                            val originalFile = File(originalPath)
                            tempFile.renameTo(originalFile)

                            // Notify Media Scanner
                            triggerMediaScanner(originalFile)
                            resultLog.append("Unified: ${originalFile.name} (Combined & packaged successfully, video deleted)\n")
                            totalCleanedCount++
                        } else {
                            if (tempFile.exists()) tempFile.delete()
                            resultLog.append("In-place assembly failed for ${baseName}\n")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed in-place DCIM compilation for $baseName in ${targetDir.name}", e)
                        resultLog.append("Error unifying ${baseName} in ${targetDir.name}: ${e.message}\n")
                    }
                }
            }
        }

        if (totalCleanedCount > 0) {
            showSuccessNotification("DCIM Cleanup: Unified $totalCleanedCount side-by-side pairs.")
        }
        resetNotification("Running background Live Photo assembler...")

        resultLog.append("DCIM recursive consolidation completed. Unified pairs: $totalCleanedCount\n")
        return resultLog.toString()
    }

    private fun triggerMediaScanner(file: File) {
        val intent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE)
        intent.data = android.net.Uri.fromFile(file)
        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            
            val syncChannel = NotificationChannel(
                "LivePhotoSyncChannel",
                "Live Photo Sync Progress",
                NotificationManager.IMPORTANCE_LOW
            )
            manager?.createNotificationChannel(syncChannel)

            val successChannel = NotificationChannel(
                "LivePhotoSuccessChannel",
                "Live Photo Sync Completion",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            manager?.createNotificationChannel(successChannel)
        }
    }

    private fun createNotification(text: String): Notification {
        val stopIntent = Intent(this, LivePhotoSyncService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, "LivePhotoSyncChannel")
            .setContentTitle("Syncthing Live Photo Client")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setOngoing(true)
            .setSilent(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Service", stopPendingIntent)
            .build()
    }

    private fun updateNotificationProgress(fileName: String, progress: Int, current: Int, total: Int) {
        val stopIntent = Intent(this, LivePhotoSyncService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val builder = NotificationCompat.Builder(this, "LivePhotoSyncChannel")
            .setContentTitle("Processing $current of $total images")
            .setContentText("Current: $fileName")
            .setSubText("$progress%")
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(100, progress, false)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Service", stopPendingIntent)
        
        manager.notify(101, builder.build())
    }

    private fun showSuccessNotification(message: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val builder = NotificationCompat.Builder(this, "LivePhotoSuccessChannel")
            .setContentTitle("Sync Completed Successfully")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        
        // Use a unique ID for completion notifications so they don't overwrite each other
        manager.notify(System.currentTimeMillis().toInt(), builder.build())
    }

    private fun resetNotification(text: String) {
        val stopIntent = Intent(this, LivePhotoSyncService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val builder = NotificationCompat.Builder(this, "LivePhotoSyncChannel")
            .setContentTitle("Syncthing Live Photo Client")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setOngoing(true)
            .setSilent(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Service", stopPendingIntent)
        manager.notify(101, builder.build())
    }

    override fun onDestroy() {
        isRunning = false
        bufferObserver?.stopWatching()
        handler.removeCallbacks(scanRunnable)
        serviceScope.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}