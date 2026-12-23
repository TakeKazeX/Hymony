package com.claudex.hymony.dtcp

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** DTCP v1 uses a fixed 8 KiB page even at a file boundary. */
internal class Pages {
    private val page = ByteBuffer.allocate(8192)

    fun send(file: InputStream, wire: OutputStream, remaining: Long): Int {
        val length = file.read(page.array(), OFFSET, minOf((page.capacity() - OFFSET).toLong(), remaining).toInt())
        if (length <= 0) throw IOException("暂存文件不完整")
        page.putShort(0, MAGIC)
        page.putInt(2, length)
        page.array().fill(0, OFFSET + length, page.capacity())
        wire.write(page.array())
        return length
    }

    fun receive(wire: DataInputStream, file: OutputStream, remaining: Long): Int {
        wire.readFully(page.array())
        val length = page.getInt(2)
        if (page.getShort(0) != MAGIC || length <= 0 || length > page.capacity() - OFFSET || length > remaining) {
            throw IOException("文件数据页无效")
        }
        file.write(page.array(), OFFSET, length)
        return length
    }

    companion object {
        private const val MAGIC: Short = 0x0c0d
        private const val OFFSET = 6
        private val HEADER = ByteBuffer.allocate(18)
            .putShort(MAGIC).putInt(1).putInt(8).putInt(OFFSET).putInt(0).array()

        fun start(out: OutputStream) {
            out.write(HEADER)
        }

        fun verify(input: DataInputStream) {
            val header = ByteArray(HEADER.size)
            input.readFully(header)
            if (!header.contentEquals(HEADER)) throw IOException("不支持的文件传输格式")
        }
    }
}
