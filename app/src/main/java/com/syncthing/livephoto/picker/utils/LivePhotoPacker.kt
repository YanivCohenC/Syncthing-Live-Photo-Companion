package com.syncthing.livephoto.picker.utils

import android.content.Context
import android.util.Log
import java.io.*
import java.nio.charset.StandardCharsets

/**
 * Sews an EXIF/HEIF image with an MP4/MOV payload into a single unified
 * Google Camera Motion Photo.
 *
 * IMPORTANT HEIC NOTE:
 * Unlike JPEG (which just gets a new APP1/XMP segment), Google's HEIC motion
 * photos work by editing the XMP metadata item that ALREADY exists inside the
 * HEIF container (added by the camera) rather than writing a brand new one.
 * That means real box-level surgery on the `meta/iinf`/`meta/iloc` tables:
 *
 *   1. Find the existing XMP item (type "mime", content-type
 *      "application/rdf+xml") that the `iref` box's `cdsc` entry says
 *      describes the primary image item.
 *   2. Inject GCamera/Container/Item attributes + a <Container:Directory>
 *      block into that item's existing <rdf:Description>, in place.
 *   3. Because that item's byte length changes, patch its `iloc` extent
 *      length, and shift every OTHER item's `iloc` extent offset that sits
 *      later in the file by the same delta (their bytes physically moved).
 *   4. Patch `mdat`'s declared box size by the same delta.
 *   5. Append the video as a real top-level ISO-BMFF box: 4-byte big-endian
 *      size + ASCII "mpvd" + raw video bytes (NOT a raw byte append).
 *
 * Limitation: if the source HEIC has no existing XMP item at all (some
 * non-Apple capture pipelines), this falls back to failing loudly rather
 * than silently producing a file Google Photos won't recognize. Adding a
 * brand new item from scratch is a bigger change (grows `meta`, which shifts
 * `mdat`'s start) and isn't implemented here since real-world phone photos
 * always carry one.
 */
object LivePhotoPacker {
    private const val TAG = "LivePhotoPacker"

    // ---------------------------------------------------------------------
    // Public entry point
    // ---------------------------------------------------------------------

    fun assemble(imageFile: File, videoFile: File, destFile: File, context: Context): Boolean {
        return try {
            val imageBytes = imageFile.readBytes()
            val isJpeg = imageBytes.size > 2 &&
                    imageBytes[0] == 0xFF.toByte() && imageBytes[1] == 0xD8.toByte()
            val videoExt = videoFile.extension.lowercase(java.util.Locale.ROOT)
            val videoMime = if (videoExt == "mov") "video/quicktime" else "video/mp4"

            if (isJpeg) {
                assembleJpeg(imageBytes, videoFile, destFile, videoMime)
            } else {
                assembleHeic(imageBytes, videoFile, destFile, videoMime)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Critical failure assembling JPEG/HEIF + Motion payload", e)
            false
        }
    }

    // ---------------------------------------------------------------------
    // JPEG branch (unchanged from your original — this path was structurally
    // fine; APP1/XMP injection + plain append at EOF is the correct recipe
    // for JPEG motion photos).
    // ---------------------------------------------------------------------

    private fun createJpegMotionPhotoXMP(
        videoBytesSize: Long, primaryLength: Int, imageMime: String, videoMime: String
    ): String {
        return "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Adobe XMP Core 5.1.0-jc003\">\n" +
                "  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n" +
                "    <rdf:Description rdf:about=\"\"\n" +
                "        xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n" +
                "        xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n" +
                "        xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n" +
                "        GCamera:MotionPhoto=\"1\"\n" +
                "        GCamera:MotionPhotoVersion=\"1\"\n" +
                "        GCamera:MotionPhotoPresentationTimestampUs=\"0\"\n" +
                "        GCamera:MicroVideoOffset=\"${videoBytesSize}\">\n" +
                "      <Container:Directory>\n" +
                "        <rdf:Seq>\n" +
                "          <rdf:li rdf:parseType=\"Resource\">\n" +
                "            <Item:Mime>${imageMime}</Item:Mime>\n" +
                "            <Item:Semantic>Primary</Item:Semantic>\n" +
                "            <Item:Length>${primaryLength}</Item:Length>\n" +
                "            <Item:Padding>0</Item:Padding>\n" +
                "          </rdf:li>\n" +
                "          <rdf:li rdf:parseType=\"Resource\">\n" +
                "            <Item:Mime>${videoMime}</Item:Mime>\n" +
                "            <Item:Semantic>MotionPhoto</Item:Semantic>\n" +
                "            <Item:Length>${videoBytesSize}</Item:Length>\n" +
                "            <Item:Padding>0</Item:Padding>\n" +
                "          </rdf:li>\n" +
                "        </rdf:Seq>\n" +
                "      </Container:Directory>\n" +
                "    </rdf:Description>\n" +
                "  </rdf:RDF>\n" +
                "</x:xmpmeta>\n"
    }

    private fun assembleJpeg(
        imageBytes: ByteArray, videoFile: File, destFile: File, videoMime: String
    ): Boolean {
        val imageMime = "image/jpeg"
        val videoBytesSize = videoFile.length()

        var xmpString = createJpegMotionPhotoXMP(videoBytesSize, 0, imageMime, videoMime)

        FileOutputStream(destFile).use { fosOut ->
            val xmpNamespace = "http://ns.adobe.com/xap/1.0/"
            val xmpNamespaceBytes = ByteArray(29)
            System.arraycopy(xmpNamespace.toByteArray(StandardCharsets.UTF_8), 0, xmpNamespaceBytes, 0, 28)
            xmpNamespaceBytes[28] = 0

            var tempXmpBytes = xmpString.toByteArray(StandardCharsets.UTF_8)
            var primaryLength = imageBytes.size + 4 + xmpNamespaceBytes.size + tempXmpBytes.size

            xmpString = createJpegMotionPhotoXMP(videoBytesSize, primaryLength, imageMime, videoMime)
            tempXmpBytes = xmpString.toByteArray(StandardCharsets.UTF_8)

            primaryLength = imageBytes.size + 4 + xmpNamespaceBytes.size + tempXmpBytes.size
            xmpString = createJpegMotionPhotoXMP(videoBytesSize, primaryLength, imageMime, videoMime)
            val xmpBytes = xmpString.toByteArray(StandardCharsets.UTF_8)

            val markerLength = 2 + xmpNamespaceBytes.size + xmpBytes.size
            val app1Header = ByteArray(4)
            app1Header[0] = 0xFF.toByte()
            app1Header[1] = 0xE1.toByte()
            app1Header[2] = ((markerLength shr 8) and 0xFF).toByte()
            app1Header[3] = (markerLength and 0xFF).toByte()

            var insertIndex = 2
            if (imageBytes.size > 6 && imageBytes[2] == 0xFF.toByte() &&
                (imageBytes[3].toInt() and 0xFF) in 0xE0..0xEF
            ) {
                val segmentLength = ((imageBytes[4].toInt() and 0xFF) shl 8) or (imageBytes[5].toInt() and 0xFF)
                val nextIndex = 2 + 2 + segmentLength
                if (nextIndex < imageBytes.size - 2) insertIndex = nextIndex
            }

            fosOut.write(imageBytes, 0, insertIndex)
            fosOut.write(app1Header)
            fosOut.write(xmpNamespaceBytes)
            fosOut.write(xmpBytes)
            fosOut.write(imageBytes, insertIndex, imageBytes.size - insertIndex)
        }

        FileOutputStream(destFile, true).use { fosOut ->
            FileInputStream(videoFile).use { fisVideo ->
                val buffer = ByteArray(1024 * 64)
                var bytesRead: Int
                while (fisVideo.read(buffer).also { bytesRead = it } != -1) {
                    fosOut.write(buffer, 0, bytesRead)
                }
            }
        }
        Log.d(TAG, "Completed JPEG motion photo, video size=$videoBytesSize")
        return true
    }

    // ---------------------------------------------------------------------
    // HEIC branch — real ISO-BMFF / HEIF box surgery
    // ---------------------------------------------------------------------

    // headerSize is 8 normally, or 16 when the box uses the ISO-BMFF
    // "large size" form (32-bit size field == 1, real size follows as a
    // big-endian 64-bit value). HEIC's `mdat` box commonly uses this form
    // since the embedded image+tile data is large — this MUST be handled or
    // the parser silently fails to find mdat at all.
    private data class Box(val type: String, val offset: Int, val size: Int, val headerSize: Int)

    private fun readU32(b: ByteArray, p: Int): Long =
        ((b[p].toLong() and 0xFF) shl 24) or ((b[p + 1].toLong() and 0xFF) shl 16) or
                ((b[p + 2].toLong() and 0xFF) shl 8) or (b[p + 3].toLong() and 0xFF)

    private fun readU16(b: ByteArray, p: Int): Int =
        ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)

    private fun readU64(b: ByteArray, p: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[p + i].toLong() and 0xFF)
        return v
    }

    private fun readBoxes(b: ByteArray, start: Int, end: Int): List<Box> {
        val list = mutableListOf<Box>()
        var pos = start
        while (pos + 8 <= end) {
            var size = readU32(b, pos)
            var headerSize = 8
            if (size == 1L) {
                size = readU64(b, pos + 8)
                headerSize = 16
            }
            if (size < headerSize) break
            val type = String(b, pos + 4, 4, StandardCharsets.US_ASCII)
            list.add(Box(type, pos, size.toInt(), headerSize))
            pos += size.toInt()
        }
        return list
    }

    private data class ItemInfo(val itemId: Int, val itemType: String, val contentType: String?)

    private data class IlocEntry(
        val itemId: Int,
        val constructionMethod: Int,
        val baseOffset: Long,
        val extentOffsetFieldPos: Int,
        val extentLengthFieldPos: Int,
        val offsetFieldSize: Int,
        val lengthFieldSize: Int,
        val absoluteOffset: Long,
        val length: Long
    )

    private fun assembleHeic(
        imageBytes: ByteArray, videoFile: File, destFile: File, videoMime: String
    ): Boolean {
        // ---- 1. Top-level boxes: ftyp / meta / mdat ----
        val topBoxes = readBoxes(imageBytes, 0, imageBytes.size)
        val metaBox = topBoxes.firstOrNull { it.type == "meta" }
        val mdatBox = topBoxes.firstOrNull { it.type == "mdat" }
        if (metaBox == null || mdatBox == null) {
            Log.e(TAG, "HEIC missing meta/mdat box; not a standard camera HEIC")
            return false
        }

        // ---- 2. meta's children: pitm / iinf / iloc / iref ----
        val metaChildStart = metaBox.offset + metaBox.headerSize + 4 // box header + FullBox version/flags
        val metaChildren = readBoxes(imageBytes, metaChildStart, metaBox.offset + metaBox.size)
        val pitmBox = metaChildren.firstOrNull { it.type == "pitm" }
        val iinfBox = metaChildren.firstOrNull { it.type == "iinf" }
        val ilocBox = metaChildren.firstOrNull { it.type == "iloc" }
        val irefBox = metaChildren.firstOrNull { it.type == "iref" }
        if (iinfBox == null || ilocBox == null) {
            Log.e(TAG, "HEIC meta box missing iinf/iloc; can't locate XMP item")
            return false
        }

        // ---- primary item id from pitm ----
        var primaryItemId = -1
        if (pitmBox != null) {
            val body = pitmBox.offset + 8
            val version = imageBytes[body].toInt() and 0xFF
            primaryItemId = if (version == 0) readU16(imageBytes, body + 4)
            else readU32(imageBytes, body + 4).toInt()
        }

        // ---- enumerate iinf items, remembering mime/application-rdf+xml ones ----
        val items = mutableListOf<ItemInfo>()
        run {
            val body = iinfBox.offset + 8
            val version = imageBytes[body].toInt() and 0xFF
            var pos: Int
            val entryCount: Int
            if (version == 0) {
                entryCount = readU16(imageBytes, body + 4)
                pos = body + 6
            } else {
                entryCount = readU32(imageBytes, body + 4).toInt()
                pos = body + 8
            }
            repeat(entryCount) {
                val infeSize = readU32(imageBytes, pos).toInt()
                val infeBody = pos + 8
                val iv = imageBytes[infeBody].toInt() and 0xFF
                if (iv >= 2) {
                    val idSize = if (iv == 2) 2 else 4
                    val itemId = if (iv == 2) readU16(imageBytes, infeBody + 4)
                    else readU32(imageBytes, infeBody + 4).toInt()
                    var off = infeBody + 4 + idSize
                    off += 2 // protection_index
                    val itemType = String(imageBytes, off, 4, StandardCharsets.US_ASCII)
                    off += 4
                    var nameEnd = off
                    while (imageBytes[nameEnd] != 0.toByte()) nameEnd++
                    off = nameEnd + 1
                    var contentType: String? = null
                    if (itemType == "mime") {
                        var ctEnd = off
                        while (imageBytes[ctEnd] != 0.toByte()) ctEnd++
                        contentType = String(imageBytes, off, ctEnd - off, StandardCharsets.US_ASCII)
                    }
                    items.add(ItemInfo(itemId, itemType, contentType))
                }
                pos += infeSize
            }
        }

        // ---- find the XMP item via iref's cdsc -> primary item ----
        var xmpItemId = -1
        if (irefBox != null && primaryItemId >= 0) {
            val end = irefBox.offset + irefBox.size
            var pos = irefBox.offset + 8 + 4 // box header + FullBox version/flags
            while (pos + 8 <= end) {
                val size = readU32(imageBytes, pos).toInt()
                if (size < 8) break
                val type = String(imageBytes, pos + 4, 4, StandardCharsets.US_ASCII)
                if (type == "cdsc") {
                    val fromId = readU16(imageBytes, pos + 8)
                    val refCount = readU16(imageBytes, pos + 10)
                    if (refCount >= 1) {
                        val toId = readU16(imageBytes, pos + 12)
                        if (toId == primaryItemId) {
                            val candidate = items.firstOrNull { it.itemId == fromId }
                            if (candidate?.itemType == "mime" && candidate.contentType == "application/rdf+xml") {
                                xmpItemId = fromId
                            }
                        }
                    }
                }
                pos += size
            }
        }
        // Fallback if iref lookup didn't resolve: largest XMP-typed item.
        if (xmpItemId < 0) {
            xmpItemId = items.filter { it.itemType == "mime" && it.contentType == "application/rdf+xml" }
                .maxByOrNull { it.itemId }?.itemId ?: -1
        }
        if (xmpItemId < 0) {
            Log.e(TAG, "No existing XMP item found in HEIC; can't embed Motion Photo tags this way")
            return false
        }

        // ---- parse iloc fully, keeping field positions so we can patch in place ----
        val ilocEntries = mutableListOf<IlocEntry>()
        run {
            val body = ilocBox.offset + 8
            val version = imageBytes[body].toInt() and 0xFF
            var pos = body + 4
            val sizesByte = imageBytes[pos].toInt() and 0xFF; pos++
            val offsetSize = sizesByte shr 4
            val lengthSize = sizesByte and 0xF
            val sizesByte2 = imageBytes[pos].toInt() and 0xFF; pos++
            val baseOffsetSize = sizesByte2 shr 4
            val indexSize = if (version == 1 || version == 2) (sizesByte2 and 0xF) else 0
            val itemCount: Int
            if (version < 2) { itemCount = readU16(imageBytes, pos); pos += 2 }
            else { itemCount = readU32(imageBytes, pos).toInt(); pos += 4 }

            fun readN(n: Int, at: Int): Long {
                var v = 0L
                for (i in 0 until n) v = (v shl 8) or (imageBytes[at + i].toLong() and 0xFF)
                return v
            }

            repeat(itemCount) {
                val itemId: Int
                if (version < 2) { itemId = readU16(imageBytes, pos); pos += 2 }
                else { itemId = readU32(imageBytes, pos).toInt(); pos += 4 }
                val constructionMethod = if (version == 1 || version == 2) {
                    val cm = readU16(imageBytes, pos) and 0xF; pos += 2; cm
                } else 0
                pos += 2 // data_reference_index
                val baseOffset = readN(baseOffsetSize, pos); pos += baseOffsetSize
                val extentCount = readU16(imageBytes, pos); pos += 2
                repeat(extentCount) {
                    if ((version == 1 || version == 2) && indexSize > 0) pos += indexSize
                    val offFieldPos = pos
                    val offVal = readN(offsetSize, pos); pos += offsetSize
                    val lenFieldPos = pos
                    val lenVal = readN(lengthSize, pos); pos += lengthSize
                    ilocEntries.add(
                        IlocEntry(
                            itemId, constructionMethod, baseOffset,
                            offFieldPos, lenFieldPos, offsetSize, lengthSize,
                            baseOffset + offVal, lenVal
                        )
                    )
                }
            }
        }

        val targetEntry = ilocEntries.firstOrNull { it.itemId == xmpItemId }
        if (targetEntry == null || targetEntry.constructionMethod != 0 || targetEntry.baseOffset != 0L) {
            Log.e(TAG, "XMP item has an iloc layout this packer doesn't support patching")
            return false
        }
        val targetOffset = targetEntry.absoluteOffset.toInt()
        val targetLength = targetEntry.length.toInt()

        // ---- 3. augment the existing XMP packet in place ----
        val originalXmp = String(imageBytes, targetOffset, targetLength, StandardCharsets.UTF_8)
        val videoBytesSize = videoFile.length()
        val newXmp = try {
            injectMotionPhotoXmp(originalXmp, videoBytesSize, videoMime)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to inject Motion Photo XMP into existing packet", e)
            return false
        }
        val newXmpBytes = newXmp.toByteArray(StandardCharsets.UTF_8)
        val delta = newXmpBytes.size - targetLength

        // ---- 4. patch iloc lengths/offsets + mdat size on a mutable copy ----
        val patched = imageBytes.copyOf()
        fun writeN(value: Long, at: Int, n: Int) {
            var v = value
            for (i in (n - 1) downTo 0) {
                patched[at + i] = (v and 0xFF).toByte()
                v = v shr 8
            }
        }
        for (entry in ilocEntries) {
            if (entry.itemId == xmpItemId) {
                writeN(newXmpBytes.size.toLong(), entry.extentLengthFieldPos, entry.lengthFieldSize)
            } else if (entry.constructionMethod == 0 && entry.absoluteOffset > targetOffset) {
                writeN(entry.absoluteOffset + delta, entry.extentOffsetFieldPos, entry.offsetFieldSize)
            }
        }
        writeN((mdatBox.size + delta).toLong(), if (mdatBox.headerSize == 16) mdatBox.offset + 8 else mdatBox.offset, if (mdatBox.headerSize == 16) 8 else 4)

        // ---- 5. splice the file and append the video as a real 'mpvd' box ----
        val mdatEnd = mdatBox.offset + mdatBox.size
        FileOutputStream(destFile).use { out ->
            out.write(patched, 0, targetOffset)
            out.write(newXmpBytes)
            out.write(patched, targetOffset + targetLength, mdatEnd - (targetOffset + targetLength))
            if (mdatEnd < imageBytes.size) {
                out.write(patched, mdatEnd, imageBytes.size - mdatEnd)
            }

            val boxSize = 8L + videoBytesSize
            val header = ByteArray(8)
            for (i in 0 until 4) header[i] = ((boxSize shr (24 - 8 * i)) and 0xFF).toByte()
            header[4] = 'm'.code.toByte(); header[5] = 'p'.code.toByte()
            header[6] = 'v'.code.toByte(); header[7] = 'd'.code.toByte()
            out.write(header)

            FileInputStream(videoFile).use { fisVideo ->
                val buffer = ByteArray(1024 * 64)
                var bytesRead: Int
                while (fisVideo.read(buffer).also { bytesRead = it } != -1) {
                    out.write(buffer, 0, bytesRead)
                }
            }
        }

        Log.d(TAG, "Completed HEIC motion photo: xmp item=$xmpItemId delta=$delta video=$videoBytesSize bytes")
        return true
    }

    /**
     * Injects GCamera/Container/Item attributes into the existing
     * <rdf:Description> tag of [original] and adds a <Container:Directory>
     * listing the primary HEIC + the motion video, matching the layout
     * Google Camera itself writes. Wraps in an <?xpacket?> if not already
     * wrapped.
     */
    private fun injectMotionPhotoXmp(original: String, videoBytesSize: Long, videoMime: String): String {
        val namespaceDecls = " xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"" +
                " xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"" +
                " xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\""
        val gcameraAttrs = " GCamera:MotionPhoto=\"1\"" +
                " GCamera:MotionPhotoVersion=\"1\"" +
                " GCamera:MotionPhotoPresentationTimestampUs=\"0\""
        val directory = """
      <Container:Directory>
        <rdf:Seq>
          <rdf:li rdf:parseType="Resource">
            <Container:Item Item:Mime="image/heic" Item:Semantic="Primary" Item:Length="0" Item:Padding="8"/>
          </rdf:li>
          <rdf:li rdf:parseType="Resource">
            <Container:Item Item:Mime="$videoMime" Item:Semantic="MotionPhoto" Item:Length="$videoBytesSize" Item:Padding="0"/>
          </rdf:li>
        </rdf:Seq>
      </Container:Directory>"""

        val descRegex = Regex("<rdf:Description\\b[^>]*>")
        val match = descRegex.find(original)
            ?: throw IllegalStateException("No <rdf:Description> found in existing XMP packet")
        val openTag = match.value
        val newOpenTag = openTag.removeSuffix(">") + namespaceDecls + gcameraAttrs + ">"
        val withDirectory = original.replaceRange(match.range, newOpenTag + directory)

        return if (withDirectory.contains("<?xpacket")) {
            withDirectory
        } else {
            "<?xpacket begin='\uFEFF' id='W5M0MpCehiHzreSzNTczkc9d'?>\n$withDirectory\n<?xpacket end='w'?>\n"
        }
    }
}