package app.silvr.capture

import app.silvr.camera.RawBin
import app.silvr.camera.RawClip
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads a version 3 `.slvraw` clip from the RAW recording test ([RawClip]): its header, where each
 * complete frame is, and a frame's metadata and mosaic. A truncated last frame is left out. Frames
 * are listed by index; the file may hold them slightly out of order, since they're binned on
 * several threads.
 */
internal class ClipReader(file: File) : Closeable {
    private val raf = RandomAccessFile(file, "r")
    val header: RawClip.Header
    val frames: List<Frame>

    /** One frame record: where its metadata and its packed mosaic sit in the file. */
    data class Frame(
        val timestampNs: Long,
        val index: Int,
        val metaOffset: Long,
        val metaLength: Int,
        val offset: Long,
        val length: Int,
    )

    init {
        try {
            val head = ByteArray(RawClip.HEADER_BYTES)
            raf.readFully(head)
            val magic = String(head, 0, 8, Charsets.US_ASCII)
            require(magic == RawClip.MAGIC) { "${file.name}: $magic, not a version 3 clip (${RawClip.MAGIC})" }
            header = RawClip.readHeader(head)
            val size = raf.length()
            val record = ByteArray(RawClip.FRAME_HEADER_BYTES)
            val list = ArrayList<Frame>()
            var at = RawClip.HEADER_BYTES.toLong()
            while (at + RawClip.FRAME_HEADER_BYTES <= size) {
                raf.seek(at)
                raf.readFully(record)
                val b = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN)
                val timestamp = b.long
                val index = b.int
                val length = b.int
                val metaLength = b.int
                val metaOffset = at + RawClip.FRAME_HEADER_BYTES
                if (length < 0 || metaLength < 0 || metaLength > size - metaOffset) break
                val offset = metaOffset + metaLength
                if (length > size - offset) break
                list += Frame(timestamp, index, metaOffset, metaLength, offset, length)
                at = offset + length
            }
            frames = list.sortedBy { it.index }
        } catch (t: Throwable) {
            runCatching { raf.close() }
            throw t
        }
    }

    /** [frame]'s capture metadata, or null when its result never came. */
    fun meta(frame: Frame): RawClip.FrameMeta? {
        if (frame.metaLength < RawClip.META_CORE_BYTES) return null
        val bytes = ByteArray(frame.metaLength)
        raf.seek(frame.metaOffset)
        raf.readFully(bytes)
        return RawClip.readMeta(bytes)
    }

    /** [frame]'s Bayer mosaic, [RawClip.Header.width] × [RawClip.Header.height] samples, row by row. */
    fun mosaic(frame: Frame): ShortArray {
        val n = header.width * header.height
        require(frame.length == RawBin.packedBytes(n)) { "frame ${frame.index}: ${frame.length} bytes, expected ${RawBin.packedBytes(n)}" }
        val packed = ByteArray(frame.length)
        raf.seek(frame.offset)
        raf.readFully(packed)
        return ShortArray(n).also { RawBin.unpack10(packed, 0, n, it) }
    }

    override fun close() = raf.close()
}
