package com.example.telegrambackup

import android.app.*
import android.content.pm.ServiceInfo
import android.content.Intent
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * এই সার্ভিসটা ব্যাকগ্রাউন্ডে সবসময় চলে এবং MediaStore-এ নতুন কোনো ফাইল
 * (ছবি, ভিডিও, ডকুমেন্ট ইত্যাদি) যোগ হলেই সেটা ডিটেক্ট করে Telegram-এ পাঠায়।
 */
class BackupForegroundService : Service() {

    private lateinit var prefs: PrefsManager
    private lateinit var observer: ContentObserver
    private val workExecutor = Executors.newSingleThreadExecutor()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (::prefs.isInitialized) {
                prefs.lastHeartbeat = System.currentTimeMillis()
            }
            heartbeatHandler.postDelayed(this, 5 * 60 * 1000L)
        }
    }

    companion object {
        const val CHANNEL_ID = "backup_channel"
        const val NOTIF_ID = 1001
    }

    /** নতুন ফাইলের নিরাপদ, স্থায়ী কপি রাখার ফোল্ডার — ক্যাশের মতো সিস্টেম
     * নিজে থেকে মুছে দেয় না, তাই এখানে রাখা কপি নির্ভরযোগ্য */
    private val pendingUploadsDir: File
        get() = File(filesDir, "pending_uploads")

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsManager(this)
        pendingUploadsDir.mkdirs()
        prefs.lastHeartbeat = System.currentTimeMillis()
        heartbeatHandler.postDelayed(heartbeatRunnable, 5 * 60 * 1000L)
        startForeground(NOTIF_ID, buildNotification("Backup service is running"))

        // নতুন ফাইল এলে Android এই observer-কে নোটিফাই করবে
        observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                workExecutor.execute { scanForNewFiles() }
            }
        }

        // সব ধরনের ফাইল (ছবি, ভিডিও, ডকুমেন্ট) কভার করতে external files URI তে observer বসানো হলো
        contentResolver.registerContentObserver(
            MediaStore.Files.getContentUri("external"),
            true,
            observer
        )

        // সার্ভিস চালু হওয়ার সাথে সাথে একবার পুরনো/মিস হওয়া ফাইলও চেক করে নেওয়া হলো
        workExecutor.execute { scanForNewFiles() }

        // ইন্টারনেট ফিরে এলে সাথে সাথে বকেয়া ফাইলগুলো আপলোড করার জন্য শোনা হচ্ছে।
        // এতে নতুন কোনো ফাইল আসার জন্য অপেক্ষা করতে হয় না, নেট ফিরলেই আপলোড শুরু হয়ে যায়।
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                super.onAvailable(network)
                workExecutor.execute { scanForNewFiles() }
            }
        }
        connectivityManager.registerNetworkCallback(request, networkCallback!!)
    }

    /** ইন্টারনেট সংযোগ আছে কিনা চেক করে — না থাকলে অকারণে আপলোড চেষ্টা করা হয় না */
    private fun isInternetAvailable(): Boolean {
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // সিস্টেম মেমোরির চাপে সার্ভিস কিল করলে, এটা শেষবার দেওয়া ইন্টেন্ট সহ আবার চালু হবে
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        super.onDestroy()
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        contentResolver.unregisterContentObserver(observer)
        networkCallback?.let {
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
            } catch (e: Exception) {
                // সার্ভিস আগেই বন্ধ হয়ে গেলে callback আনরেজিস্টার করতে গিয়ে এরর হতে পারে, উপেক্ষা করা হলো
            }
        }
        workExecutor.shutdown()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * MediaStore-এ থাকা সব ফাইল দেখে, যেগুলো এখনো আপলোড হয়নি সেগুলো আপলোড করে।
     */
    private fun scanForNewFiles() {
        prefs.lastHeartbeat = System.currentTimeMillis()

        // Local holding copies are independent of network and license status.
        try {
            secureNewFilesLocally()
        } catch (_: Exception) {
            updateNotification("Local backup scan will retry")
        }

        if (!isInternetAvailable()) {
            updateNotification("Offline — files are being kept locally")
            return
        }

        // No offline grace period: the Worker must confirm an active license online.
        val licenseResult = LicenseManager.refreshLicenseBlocking(this)
        if (!licenseResult.active) {
            updateNotification("Upload paused: ${licenseResult.message}")
            return
        }

        try {
            doScanForNewFiles()
        } catch (_: Exception) {
            updateNotification("Backup running — a file will be retried")
        }
    }

    /** নতুন ফাইল (আগের সর্বোচ্চ ID-এর চেয়ে বড়) খুঁজে তার একটা কপি নিরাপদে
     * pendingUploadsDir-এ রাখে — এটা নেট থাকা না-থাকা নির্বিশেষে চলে */
    private fun secureNewFilesLocally() {
        pendingUploadsDir.mkdirs()
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE
        )
        val previousHighestId = prefs.highestKnownMediaId
        var safelyProcessedHighestId = previousHighestId

        val cursor = contentResolver.query(
            collection,
            projection,
            "${MediaStore.Files.FileColumns.SIZE} > 0 AND ${MediaStore.Files.FileColumns._ID} > ?",
            arrayOf(previousHighestId.toString()),
            "${MediaStore.Files.FileColumns._ID} ASC"
        ) ?: return

        cursor.use {
            val idCol = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val nameCol = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val mimeCol = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)

            while (it.moveToNext()) {
                val id = it.getLong(idCol)
                val originalName = it.getString(nameCol) ?: "file_$id"
                val mimeType = it.getString(mimeCol)

                // Skipped or already-uploaded rows need no local holding copy.
                if (shouldSkipFile(mimeType, originalName) || prefs.isAlreadyUploaded(id, 1)) {
                    safelyProcessedHighestId = id
                    continue
                }

                val safeName = originalName.substringAfterLast('/').substringAfterLast('\\')
                    .replace(Regex("[^A-Za-z0-9._ -]"), "_")
                    .take(120)
                    .ifBlank { "file_$id" }
                val holdingFile = File(pendingUploadsDir, "${id}_$safeName")

                if (holdingFile.exists() && holdingFile.length() > 0L) {
                    safelyProcessedHighestId = id
                    continue
                }

                val tempFile = File(pendingUploadsDir, ".$id.copying")
                val fileUri = Uri.withAppendedPath(collection, id.toString())
                val copied = try {
                    tempFile.delete()
                    val input = contentResolver.openInputStream(fileUri)
                        ?: throw IllegalStateException("Unable to open media stream")
                    input.use { source ->
                        FileOutputStream(tempFile).use { output -> source.copyTo(output) }
                    }
                    if (tempFile.length() <= 0L) {
                        throw IllegalStateException("Copied file is empty")
                    }
                    if (!tempFile.renameTo(holdingFile)) {
                        tempFile.copyTo(holdingFile, overwrite = true)
                        tempFile.delete()
                    }
                    holdingFile.exists() && holdingFile.length() > 0L
                } catch (_: Exception) {
                    tempFile.delete()
                    holdingFile.delete()
                    false
                }

                if (!copied) {
                    // Never move the MediaStore high-water mark past a failed copy.
                    break
                }
                safelyProcessedHighestId = id
            }
        }

        if (safelyProcessedHighestId > previousHighestId) {
            prefs.highestKnownMediaId = safelyProcessedHighestId
        }
    }

    private fun doScanForNewFiles() {
        if (!prefs.isConfigured()) return
        if (!LicenseManager.isUploadAllowed(this)) return

        // একটামাত্র বট — জটিলতা এড়াতে দ্বিতীয় বট ফিচার সরিয়ে ফেলা হয়েছে
        val destinations = listOf(1 to TelegramUploader(prefs.botToken, prefs.chatId))

        // ---------- ধাপ ১: আগে নিরাপদে রাখা (নতুন) ফাইলগুলো সবার আগে পাঠানো ----------
        uploadPendingHeldFiles(destinations)

        // ---------- ধাপ ২: বাকি ব্যাকলগ, ব্যবহারকারীর বাছাই করা অর্ডারে ----------
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.MIME_TYPE
        )
        val selection = "${MediaStore.Files.FileColumns.SIZE} > 0 AND ${MediaStore.Files.FileColumns._ID} <= ?"
        val backlogOrder = if (prefs.oldestFirst) "ASC" else "DESC"

        contentResolver.query(
            collection, projection, selection,
            arrayOf(prefs.highestKnownMediaId.toString()),
            "${MediaStore.Files.FileColumns.DATE_ADDED} $backlogOrder"
        )?.use { cursor ->
            val idColIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val nameColIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val mimeColIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
            while (cursor.moveToNext()) {
                if (!LicenseManager.isUploadAllowed(this)) break
                val id = cursor.getLong(idColIdx)
                val name = cursor.getString(nameColIdx) ?: "file_$id"
                val mimeType = cursor.getString(mimeColIdx)
                if (shouldSkipFile(mimeType, name)) continue
                if (uploadToAllPending(collection, id, name, destinations)) {
                    sleepBetweenUploads()
                }
            }
        }
    }

    /** আগে নিরাপদে কপি করে রাখা ফাইলগুলো (pendingUploadsDir) আপলোড করে।
     * সফল হলে, বা আগেই সব ডেস্টিনেশনে পাঠানো হয়ে থাকলে, কপিটা মুছে ফেলা হয়। */
    private fun uploadPendingHeldFiles(destinations: List<Pair<Int, TelegramUploader>>) {
        val files = pendingUploadsDir.listFiles() ?: return
        for (file in files) {
            if (!LicenseManager.isUploadAllowed(this)) return
            val id = file.name.substringBefore('_').toLongOrNull() ?: continue
            val name = file.name.substringAfter('_', file.name)

            val pendingDestinations = destinations.filter { (ch, _) -> !prefs.isAlreadyUploaded(id, ch) }
            if (pendingDestinations.isEmpty()) {
                file.delete() // আগেই সব জায়গায় পাঠানো হয়ে গেছে
                continue
            }

            var attempted = false
            for ((channelIndex, uploader) in pendingDestinations) {
                if (!LicenseManager.isUploadAllowed(this)) break
                val success = uploader.uploadFile(file, name)
                attempted = true
                if (success) {
                    prefs.markUploaded(id, channelIndex)
                    prefs.incrementMiningCount()
                    updateNotification("Last uploaded: $name")
                }
            }
            if (attempted) sleepBetweenUploads()

            val stillPending = destinations.any { (ch, _) -> !prefs.isAlreadyUploaded(id, ch) }
            if (!stillPending) file.delete()
        }
    }

    /** Telegram-এর API পলিসি অনুযায়ী সেকেন্ডে ১টার বেশি মেসেজ পাঠানো উচিত না —
     * তাই প্রতিটা সফল আপলোডের পর ১ সেকেন্ড বিরতি দেওয়া হয়, যাতে রেট-লিমিটে
     * (429 Too Many Requests) না পড়ে */
    private fun sleepBetweenUploads() {
        try {
            Thread.sleep(1000)
        } catch (e: InterruptedException) {
            // কিছু করার দরকার নেই
        }
    }

    /** mime type ও এক্সটেনশন দেখে, ইউজারের সেটিংস অনুযায়ী এই ফাইল স্কিপ করা উচিত কিনা তা ঠিক করে */
    private fun shouldSkipFile(mimeType: String?, fileName: String): Boolean {
        val mime = mimeType ?: ""
        val ext = fileName.substringAfterLast('.', "").lowercase()

        return when {
            prefs.skipImages && mime.startsWith("image/") -> true
            prefs.skipVideos && mime.startsWith("video/") -> true
            prefs.skipAudio && mime.startsWith("audio/") -> true
            prefs.skipArchives && ext in setOf("zip", "rar", "7z", "tar", "gz") -> true
            prefs.skipDocuments && (
                mime.startsWith("application/pdf") ||
                    mime.startsWith("text/") ||
                    mime.contains("document") ||
                    ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt")
                ) -> true
            else -> false
        }
    }

    /** একটা নির্দিষ্ট ফাইল, যেসব ডেস্টিনেশনে এখনো যায়নি সেখানে পাঠায়।
     * রিটার্ন করে true যদি অন্তত একবার আপলোডের চেষ্টা হয় (তখনই বিরতি দেওয়ার দরকার হয়) */
    private fun uploadToAllPending(
        collection: Uri,
        id: Long,
        name: String,
        destinations: List<Pair<Int, TelegramUploader>>
    ): Boolean {
        val pendingDestinations = destinations.filter { (channelIndex, _) ->
            !prefs.isAlreadyUploaded(id, channelIndex)
        }
        if (pendingDestinations.isEmpty()) return false // সবগুলোতেই আগে পাঠানো হয়ে গেছে

        val fileUri = Uri.withAppendedPath(collection, id.toString())
        val localCopy = copyToCache(fileUri, name) ?: return false

        var attempted = false
        for ((channelIndex, uploader) in pendingDestinations) {
            if (!LicenseManager.isUploadAllowed(this)) break
            val success = uploader.uploadFile(localCopy, name)
            attempted = true
            if (success) {
                prefs.markUploaded(id, channelIndex)
                prefs.incrementMiningCount()
                updateNotification("Last uploaded: $name")
            }
            // ব্যর্থ হলে মার্ক করা হচ্ছে না, পরের স্ক্যানে শুধু এই চ্যানেলেই আবার চেষ্টা হবে
        }

        localCopy.delete() // ক্যাশ থেকে মুছে ফেলা, ফোনের আসল ফাইল অক্ষত থাকে
        return attempted
    }

    /** কনটেন্ট URI থেকে ফাইলটা অ্যাপের ক্যাশে কপি করে, কারণ আপলোডের জন্য একটা real File লাগে */
    private fun copyToCache(uri: Uri, displayName: String): File? {
        return try {
            val safeName = displayName.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[^A-Za-z0-9._ -]"), "_")
                .take(120)
                .ifBlank { "backup_file" }
            val outFile = File(cacheDir, "${System.nanoTime()}_$safeName")
            val input = contentResolver.openInputStream(uri) ?: return null
            input.use { source ->
                FileOutputStream(outFile).use { output -> source.copyTo(output) }
            }
            if (outFile.length() > 0L) outFile else {
                outFile.delete()
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun buildNotification(text: String): Notification {
        val channel = NotificationChannel(
            CHANNEL_ID, "Backup Service", NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Syncora")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val notification = buildNotification(text)
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification)
    }
}
