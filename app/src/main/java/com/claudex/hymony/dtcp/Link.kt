package com.claudex.hymony.dtcp

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** The name Huawei Share gives a file that carries shared text; without a link it knows no other way to send text. */
internal const val TEXT_FILE = "HuaweiShare_content_share.txt"
/** Newer systems use the second name. */
internal val textFiles = setOf(TEXT_FILE, "Huawei Share.txt")

private val address = Regex("""https?://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+""", RegexOption.IGNORE_CASE)

/** The first web address in a text. Huawei Share sends only that one as a link. */
internal fun webLink(text: String) = address.find(text)?.value?.trimEnd('.', ',', ';', ':', '!', '?', '\'')

/** A link travels as bytes instead of a file. [text] is everything that was shared, [url] the web address in it. */
data class Link(val text: String, val url: String?) {
    /** Huawei Share reads a serialized Java object, which is written here field by field. HarmonyOS fills in the [sender] too. */
    fun encode(sender: String): ByteArray = ByteArrayOutputStream().also { bytes ->
        val content = listOf(null, "Hymony", sender, "com.claudex.hymony", url, text, null, null, null)
        with(DataOutputStream(bytes)) {
            writeInt(MAGIC)
            writeByte(OBJECT)
            writeByte(CLASS)
            writeUTF(CLASS_NAME)
            writeLong(CLASS_VERSION)
            writeByte(SERIALIZABLE)
            writeShort(1 + FIELDS.size)
            writeByte('I'.code)
            writeUTF("mSendDirectArrivalType")
            FIELDS.forEach { (name, type) ->
                writeByte(type.first().code)
                writeUTF(name)
                writeByte(STRING)
                writeUTF(type)
            }
            writeByte(END)
            writeByte(NULL)
            writeInt(1)
            content.forEach {
                if (it == null) writeByte(NULL) else {
                    writeByte(STRING)
                    writeUTF(it)
                }
            }
        }
    }.toByteArray()

    companion object {
        const val LIMIT = 409_600
        private const val LONGEST = 2000

        /** Null for texts to send as a file: those without a web address, and long ones, of which Huawei Share would only show the address. */
        fun of(text: String) = if (text.length > LONGEST) null else webLink(text)?.let { Link(text, it) }

        private const val MAGIC = 0xaced0005.toInt()
        private const val NULL = 0x70
        private const val REFERENCE = 0x71
        private const val CLASS = 0x72
        private const val OBJECT = 0x73
        private const val STRING = 0x74
        private const val ARRAY = 0x75
        private const val END = 0x78
        private const val SERIALIZABLE = 2
        private const val FIRST_HANDLE = 0x7e0000
        private const val CLASS_NAME = "com.huawei.android.hwshare.file.DirectArrivalUriInfo"
        private const val CLASS_VERSION = 4155957984464590868
        private const val TEXT = "Ljava/lang/String;"
        private const val BYTES = "[B"
        private val FIELDS = listOf("mSenderAppIcon" to BYTES, "mSenderAppName" to TEXT, "mSenderName" to TEXT,
            "mSenderPkgName" to TEXT, "mSharingContentInfo" to TEXT, "mSharingDescription" to TEXT,
            "mSharingExtraInfo" to TEXT, "mSharingExtraInfo2" to TEXT, "mSharingPicture" to BYTES)

        /** App services and service cards, which may also carry a web address. */
        private val SERVICES = setOf("com.huawei.android.hwshare.file.ShareFaInfo", "com.huawei.android.hwshare.file.ServiceInfo")
        /** Apps may share an address of their own and add the web page in another field. */
        private val ADDRESSES = listOf("mSharingContentInfo", "mLink", "mSharingExtraInfo2", "mSharingExtraInfo", "mExtra1", "mExtra2")
        private val WORDS = listOf("mSharingDescription", "mPreviewTitle", "mPreviewContent")

        /** Reads nothing but the texts in these classes: anyone nearby can send these bytes, so they must not create objects. */
        fun decode(data: ByteArray, trace: (String) -> Unit = {}): Link {
            val (name, values) = Reader(data).read()
            val fields = values.mapNotNull { (field, value) -> (value as? String)?.takeIf(String::isNotBlank)?.let { field to it } }.toMap()
            trace("DTCP<< link fields=${fields.size}")
            val url = ADDRESSES.firstNotNullOfOrNull { fields[it]?.let(::webLink) }
            val content = if (name in SERVICES) url ?: throw IOException("对方分享的是鸿蒙应用服务，本机无法打开")
            else fields["mSharingContentInfo"] ?: throw IOException("链接内容为空")
            val text = WORDS.mapNotNull(fields::get).distinct().joinToString("\n")
            return Link(when {
                text.isEmpty() -> content
                content in text -> text
                else -> "$text\n$content"
            }, url)
        }
    }

    private class Reader(data: ByteArray) {
        private val input = DataInputStream(data.inputStream())
        private val handles = mutableListOf<Any?>()

        private fun invalid(): Nothing = throw IOException("链接格式无效")
        private fun expect(value: Boolean) { if (!value) invalid() }

        /** The class description with its fields as name and type. */
        private fun type(): Pair<String, List<Pair<String, Char>>> {
            val name = input.readUTF()
            input.readLong()
            val slot = handles.size
            handles.add(null)
            expect(input.readUnsignedByte() == SERIALIZABLE)
            val fields = List(input.readUnsignedShort()) {
                val code = input.readUnsignedByte().toChar()
                val field = input.readUTF()
                if (code == 'L' || code == '[') when (input.readUnsignedByte()) {
                    STRING -> handles.add(input.readUTF())
                    REFERENCE -> input.readInt()
                    else -> invalid()
                }
                field to code
            }
            expect(input.readUnsignedByte() == END && input.readUnsignedByte() == NULL)
            return (name to fields).also { handles[slot] = it }
        }

        private fun value(): Any? = when (input.readUnsignedByte()) {
            NULL -> null
            REFERENCE -> handles.getOrElse(input.readInt() - FIRST_HANDLE) { invalid() }
            STRING -> input.readUTF().also(handles::add)
            ARRAY -> {
                when (input.readUnsignedByte()) {
                    CLASS -> expect(type().first == BYTES)
                    REFERENCE -> expect((handles.getOrNull(input.readInt() - FIRST_HANDLE) as? Pair<*, *>)?.first == BYTES)
                    else -> invalid()
                }
                val slot = handles.size
                handles.add(null)
                val size = input.readInt()
                expect(size in 0..input.available())
                ByteArray(size).also(input::readFully).also { handles[slot] = it }
            }
            else -> invalid()
        }

        fun read(): Pair<String, Map<String, Any?>> {
            expect(input.readInt() == MAGIC && input.readUnsignedByte() == OBJECT && input.readUnsignedByte() == CLASS)
            val (name, fields) = type()
            expect(name == CLASS_NAME || name in SERVICES)
            handles.add(null)
            return name to fields.associate { (field, code) ->
                field to when (code) {
                    'I' -> input.readInt()
                    'L', '[' -> value()
                    else -> invalid()
                }
            }
        }
    }
}
