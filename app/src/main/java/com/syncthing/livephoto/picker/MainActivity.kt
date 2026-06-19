package com.syncthing.livephoto.picker

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.syncthing.livephoto.picker.services.LivePhotoSyncService
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

/**
 * Diagnostic Center & Manual Assembly Interface.
 * Allows Pixel XL users to manually force scans, request legacy system permissions,
 * and view live troubleshooting terminal lines for Syncthing conversions!
 */
class MainActivity : AppCompatActivity() {

    private val STORAGE_PERMISSION_CODE = 1002
    private val backgroundExecutor = Executors.newSingleThreadExecutor()

    private lateinit var txtStatus: TextView
    private lateinit var txtPermissions: TextView
    private lateinit var txtLogs: TextView
    private lateinit var btnScanBuffer: Button
    private lateinit var btnScanDcim: Button
    private lateinit var btnRestartService: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Start the background service immediately on launch
        val serviceIntent = Intent(this, LivePhotoSyncService::class.java)
        startForegroundService(serviceIntent)

        setContentView(R.layout.activity_main)

        txtStatus = findViewById(R.id.txtStatus)
        txtPermissions = findViewById(R.id.txtPermissions)
        txtLogs = findViewById(R.id.txtLogs)
        btnScanBuffer = findViewById(R.id.btnScanBuffer)
        btnScanDcim = findViewById(R.id.btnScanDcim)
        btnRestartService = findViewById(R.id.btnRestartService)

        // Request file system permissions required for Android 10
        checkAndRequestPermissions()

        // Button 1: Scan & Pair buffer folder files manually
        btnScanBuffer.setOnClickListener {
            appendLog("Manual scan of Syncthing/Incoming initialized...")
            backgroundExecutor.execute {
                val incomingDir = File(Environment.getExternalStorageDirectory(), "Syncthing/Incoming")
                if (!incomingDir.exists()) {
                    incomingDir.mkdirs()
                }

                try {
                    // Start service foreground sequence
                    val intent = Intent(this@MainActivity, LivePhotoSyncService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(intent)
                    } else {
                        startService(intent)
                    }

                    val files = incomingDir.listFiles() ?: emptyArray()
                    runOnUiThread {
                        appendLog("Found ${files.size} raw files in Syncthing/Incoming:")
                        for (f in files.take(3)) {
                            appendLog(" - ${f.name} (${f.length() / 1024} KB)")
                        }
                        if (files.size > 3) appendLog(" - ... and ${files.size - 3} more files.")
                        appendLog("Launching pairing execution...")
                    }
                } catch (e: Exception) {
                    runOnUiThread { appendLog("Failed buffer launch: ${e.message}") }
                }
            }
        }

        // Button 2: Scan & Clean DCIM duplicate folders directly (forces side-by-side matching!)
        btnScanDcim.setOnClickListener {
            appendLog("Interactive DCIM recursive duplicate search and consolidation starting...")
            backgroundExecutor.execute {
                val dcimParent = File(Environment.getExternalStorageDirectory(), "DCIM")
                if (!dcimParent.exists()) {
                    runOnUiThread { appendLog("Folder /sdcard/DCIM missing or un-mounted.") }
                    return@execute
                }

                val targets = getAllDirectoriesRecursively(dcimParent)
                runOnUiThread { appendLog("Found ${targets.size} nested folders under /sdcard/DCIM/ to inspect.") }

                var successCount = 0

                for (targetDir in targets) {
                    val files = targetDir.listFiles() ?: emptyArray()
                    val images = files.filter { it.extension.lowercase(Locale.ROOT) in listOf("heic", "heif", "jpg", "jpeg") }
                    val videos = files.filter { it.extension.lowercase(Locale.ROOT) in listOf("mov", "mp4") }

                    if (images.isNotEmpty() || videos.isNotEmpty()) {
                        val relPath = targetDir.absolutePath.replace(dcimParent.absolutePath, "DCIM")
                        runOnUiThread {
                            appendLog("Reading /${relPath} structure:")
                            appendLog(" -> Image files (.heic/.jpg): ${images.size}")
                            appendLog(" -> Video components (.mov/.mp4): ${videos.size}")
                        }
                    }

                    for (img in images) {
                        val baseName = img.nameWithoutExtension
                        val matchingVid = videos.find { it.nameWithoutExtension.equals(baseName, ignoreCase = true) }

                        if (matchingVid != null && matchingVid.exists() && img.exists()) {
                            runOnUiThread { appendLog("Found unpaired couple in ${targetDir.name}: ${img.name} + ${matchingVid.name}") }
                            runOnUiThread { appendLog("Unifying ${img.name} + ${matchingVid.name} inside ${targetDir.name}...") }
                            try {
                                val ext = img.extension.lowercase(Locale.ROOT)
                                val tempFile = File(targetDir, "${baseName}_temp.${ext}")

                                val ok = com.syncthing.livephoto.picker.utils.LivePhotoPacker.assemble(img, matchingVid, tempFile, this@MainActivity)
                                if (ok) {
                                    val destinationPath = img.absolutePath
                                    img.delete()
                                    matchingVid.delete()
                                    tempFile.renameTo(File(destinationPath))

                                    // Update media indexes so gallery refreshes item metadata
                                    val mediaIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE)
                                    mediaIntent.data = android.net.Uri.fromFile(File(destinationPath))
                                    sendBroadcast(mediaIntent)

                                    runOnUiThread { appendLog("SUCCESS: Consolidated ${baseName}.${ext}! Original video cleaned.") }
                                    successCount++
                                } else {
                                    if (tempFile.exists()) tempFile.delete()
                                    runOnUiThread { appendLog("FAILED: Binary packer failed for ${baseName} in ${targetDir.name}") }
                                }
                            } catch (e: Exception) {
                                runOnUiThread { appendLog("ERROR un-pairing ${baseName} in ${targetDir.name}: ${e.message}") }
                            }
                        }
                    }
                }
                runOnUiThread { appendLog("Manual duplicate loop cleared. Total couples unified: $successCount") }
            }
        }

        // Button 3: Service restarter
        btnRestartService.setOnClickListener {
            appendLog("Rebooting background LivePhotoSyncService...")
            try {
                val intent = Intent(this, LivePhotoSyncService::class.java)
                stopService(intent)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                appendLog("Service successfully started under foreground Priority.")
            } catch (e: Exception) {
                appendLog("Error: ${e.message}")
            }
        }

        updateStatus()
    }

    private fun checkAndRequestPermissions() {
        val list = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        if (list.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, list.toTypedArray(), STORAGE_PERMISSION_CODE)
            txtPermissions.text = "Permission Status: REQUESTED/AWAITING"
            txtPermissions.setTextColor(ContextCompat.getColor(this, android.R.color.holo_orange_dark))
        } else {
            txtPermissions.text = "Permission Status: GRANTED (Active Legacy Access)"
            txtPermissions.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
            appendLog("File storage permissions validated (Legacy Directory access enabled).")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == STORAGE_PERMISSION_CODE) {
            var ok = true
            for (res in grantResults) {
                if (res != PackageManager.PERMISSION_GRANTED) ok = false
            }
            if (ok) {
                txtPermissions.text = "Permission Status: GRANTED"
                txtPermissions.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
                appendLog("Permissions granted. Sync observer initiated.")
                val intent = Intent(this, LivePhotoSyncService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            } else {
                txtPermissions.text = "Permission Status: DENIED"
                txtPermissions.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_dark))
                appendLog("Critical Warning: Permission denied. App cannot read raw content.")
            }
        }
    }

    private fun updateStatus() {
        txtStatus.text = "Client Status: ACTIVE\nWatching: FileObserver & 15s Sweeps"
        appendLog("Diagnostic terminal ready to consolidate.")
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

    private fun appendLog(msg: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        txtLogs.append("[$t] $msg\n")
    }
}