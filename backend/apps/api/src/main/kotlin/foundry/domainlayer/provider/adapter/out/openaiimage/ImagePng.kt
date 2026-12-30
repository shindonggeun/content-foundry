package foundry.domainlayer.provider.adapter.out.openaiimage

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

private const val SIGNATURE = 0x89504e470d0a1a0aUL
private const val IHDR = 0x49484452
private const val IDAT = 0x49444154
private const val IEND = 0x49454e44

/** 헤더의 크기와 청크 길이를 먼저 확인하고 픽셀은 메모리에서 읽는다. */
internal fun isImagePng(bytes: ByteArray, width: Int, height: Int): Boolean {
    if (!hasPngChunks(bytes, width, height)) return false
    val reader = ImageIO.getImageReadersByFormatName("png").next()
    return try {
        MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            reader.setInput(input, true, true)
            val image = reader.read(0)
            image.width == width && image.height == height
        }
    } finally {
        reader.dispose()
    }
}

private fun hasPngChunks(bytes: ByteArray, width: Int, height: Int): Boolean {
    val png = ByteBuffer.wrap(bytes)
    if (png.remaining() < 33 || png.long.toULong() != SIGNATURE || png.getInt(8) != 13 ||
        png.getInt(12) != IHDR || png.getInt(16) != width || png.getInt(20) != height
    ) return false
    val crc = CRC32()
    var hasData = false
    while (png.remaining() >= 12) {
        val length = png.int
        val typeStart = png.position()
        val type = png.int
        if (length < 0 || length > png.remaining() - 4) return false
        crc.reset()
        crc.update(bytes, typeStart, length + 4)
        png.position(png.position() + length)
        if (png.int != crc.value.toInt()) return false
        when (type) {
            IHDR -> if (typeStart != 12) return false
            IDAT -> hasData = true
            IEND -> return hasData && length == 0 && !png.hasRemaining()
        }
    }
    return false
}
