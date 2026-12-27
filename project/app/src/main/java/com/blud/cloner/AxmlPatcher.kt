package com.blud.cloner

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Edits Android's binary XML (AndroidManifest.xml inside an APK) and resources.arsc. */
class AxmlPatcher(private val src: ByteArray) {

    private class Attr(val pos: Int, val key: String, val value: String?)
    private class Element(val tag: String, val attrs: List<Attr>, val owner: Element?) {
        var launcher = false
        fun attr(key: String) = attrs.firstOrNull { it.key == key }
    }

    private val buf = ByteBuffer.wrap(src).order(ByteOrder.LITTLE_ENDIAN)
    private val strings = ArrayList<String>()
    private val added = ArrayList<String>()
    private val elements = ArrayList<Element>()
    private var poolStart = -1
    private var utf8 = false

    init {
        require(src.size > 8 && u16(0) == 0x0003) { "Not a binary AndroidManifest.xml" }
        parse()
    }

    private fun u8(p: Int) = src[p].toInt() and 0xFF
    private fun u16(p: Int) = buf.getShort(p).toInt() and 0xFFFF
    private fun i32(p: Int) = buf.getInt(p)

    private fun parse() {
        var ids = IntArray(0)
        val stack = ArrayList<Element>()
        var p = u16(2)
        while (p + 8 <= src.size) {
            val type = u16(p)
            val header = u16(p + 2)
            val size = i32(p + 4)
            require(size >= 8 && p + size <= src.size) { "Damaged manifest" }
            when (type) {
                0x0001 -> readPool(p)
                0x0180 -> ids = IntArray((size - header) / 4) { i32(p + header + it * 4) }
                0x0102 -> {
                    val ext = p + header
                    val tag = strings[i32(ext + 4)]
                    val first = ext + u16(ext + 8)
                    val each = u16(ext + 10)
                    val attrs = (0 until u16(ext + 12)).map { n ->
                        val a = first + n * each
                        val nameIndex = i32(a + 4)
                        val id = if (nameIndex < ids.size) ids[nameIndex] else 0
                        val key = KNOWN[id] ?: strings[nameIndex]
                        val value = if (u8(a + 15) == 0x03) strings[i32(a + 16)] else null
                        Attr(a, key, value)
                    }
                    val element = Element(tag, attrs, stack.lastOrNull())
                    if (tag == "category" &&
                        element.attr("name")?.value == "android.intent.category.LAUNCHER"
                    ) {
                        // category -> intent-filter -> activity
                        stack.getOrNull(stack.size - 2)?.launcher = true
                    }
                    elements.add(element)
                    stack.add(element)
                }
                0x0103 -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
            }
            p += size
        }
        require(poolStart >= 0 && elements.isNotEmpty()) { "Damaged manifest" }
    }

    private fun readPool(p: Int) {
        poolStart = p
        val count = i32(p + 8)
        utf8 = i32(p + 16) and 0x100 != 0
        val data = p + i32(p + 20)
        val header = u16(p + 2)
        for (i in 0 until count) {
            var s = data + i32(p + header + i * 4)
            if (utf8) {
                s += if (u8(s) and 0x80 != 0) 2 else 1   // skip UTF-16 length
                var len = u8(s++)
                if (len and 0x80 != 0) len = ((len and 0x7F) shl 8) or u8(s++)
                strings.add(String(src, s, len, Charsets.UTF_8))
            } else {
                var len = u16(s)
                s += 2
                if (len and 0x8000 != 0) {
                    len = ((len and 0x7FFF) shl 16) or u16(s)
                    s += 2
                }
                strings.add(String(src, s, len * 2, Charsets.UTF_16LE))
            }
        }
    }

    val packageName: String
        get() = elements.first { it.tag == "manifest" }.attr("package")?.value
            ?: error("Manifest has no package name")

    /** Permissions this app defines itself. Two apps can't both define the same one. */
    fun declaredPermissions(): Set<String> = elements
        .filter { it.tag in PERMISSION_TAGS }
        .mapNotNull { it.attr("name")?.value }
        .toSet()

    fun patch(newPackage: String, label: String?, ownPermissions: Set<String>): ByteArray {
        val old = packageName
        val out = src.copyOf()
        val w = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        fun set(a: Attr, text: String) {
            var index = added.indexOf(text)
            if (index < 0) {
                added.add(text)
                index = added.size - 1
            }
            index += strings.size
            w.putInt(a.pos + 8, index)
            out[a.pos + 15] = 0x03
            w.putInt(a.pos + 16, index)
        }

        fun unique(s: String) = when {
            s == old -> newPackage
            s.startsWith("$old.") -> newPackage + s.substring(old.length)
            else -> "$s.$newPackage"
        }

        // Class names must keep pointing at the ORIGINAL code.
        fun fullClass(s: String) = when {
            s.startsWith(".") -> old + s
            !s.contains('.') -> "$old.$s"
            else -> s
        }

        added.clear()
        for (e in elements) {
            for (a in e.attrs) {
                val v = a.value
                if (a.key == "label") {
                    val mainScreen = e.tag == "application" || e.launcher
                    if (label != null && mainScreen) set(a, label)
                    continue
                }
                if (v == null) continue
                when {
                    e.tag == "manifest" && a.key == "package" -> set(a, newPackage)
                    e.tag == "manifest" && a.key == "sharedUserId" -> set(a, unique(v))
                    e.tag == "provider" && a.key == "authorities" ->
                        set(a, v.split(';').joinToString(";") { unique(it) })
                    a.key == "taskAffinity" && (v == old || v.startsWith("$old.")) ->
                        set(a, unique(v))
                    e.tag in PERMISSION_TAGS && a.key == "name" -> set(a, unique(v))
                    a.key in PERMISSION_REFS && v in ownPermissions -> set(a, unique(v))
                    e.tag.startsWith("uses-permission") && a.key == "name" &&
                        v in ownPermissions -> set(a, unique(v))
                    e.tag in COMPONENTS && a.key in CLASS_ATTRS -> set(a, fullClass(v))
                }
            }
        }
        return rebuild(out)
    }

    /** Appends the new strings to the pool. Existing string indexes never move. */
    private fun rebuild(patched: ByteArray): ByteArray {
        val p = poolStart
        val header = u16(p + 2)
        val size = i32(p + 4)
        val count = i32(p + 8)
        val styleCount = i32(p + 12)
        val flags = i32(p + 16) and 0x1.inv() // no longer sorted
        val stringsStart = i32(p + 20)
        val stylesStart = i32(p + 24)
        val stringsEnd = if (styleCount > 0) stylesStart else size

        val data = ByteArrayOutputStream()
        data.write(patched, p + stringsStart, stringsEnd - stringsStart)
        val newOffsets = added.map { s ->
            val offset = data.size()
            if (utf8) {
                val bytes = s.toByteArray(Charsets.UTF_8)
                writeLength8(data, s.length)
                writeLength8(data, bytes.size)
                data.write(bytes)
                data.write(0)
            } else {
                require(s.length < 0x8000) { "String too long" }
                data.write(s.length and 0xFF)
                data.write(s.length shr 8)
                data.write(s.toByteArray(Charsets.UTF_16LE))
                data.write(0)
                data.write(0)
            }
            offset
        }
        while (data.size() % 4 != 0) data.write(0)

        val newCount = count + added.size
        val newStringsStart = header + (newCount + styleCount) * 4
        val styleBytes = if (styleCount > 0) size - stylesStart else 0
        val newSize = newStringsStart + data.size() + styleBytes
        val pool = ByteBuffer.allocate(newSize).order(ByteOrder.LITTLE_ENDIAN)
        pool.put(patched, p, header)
        pool.putInt(4, newSize)
        pool.putInt(8, newCount)
        pool.putInt(16, flags)
        pool.putInt(20, newStringsStart)
        pool.putInt(24, if (styleCount > 0) newStringsStart + data.size() else 0)
        for (i in 0 until count) pool.putInt(i32(p + header + i * 4))
        newOffsets.forEach { pool.putInt(it) }
        for (i in 0 until styleCount) pool.putInt(i32(p + header + (count + i) * 4))
        pool.put(data.toByteArray())
        if (styleCount > 0) pool.put(patched, p + stylesStart, styleBytes)

        val result = ByteArrayOutputStream()
        result.write(patched, 0, p)
        result.write(pool.array())
        result.write(patched, p + size, patched.size - p - size)
        val bytes = result.toByteArray()
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(4, bytes.size)
        return bytes
    }

    private fun writeLength8(o: ByteArrayOutputStream, n: Int) {
        require(n < 0x8000) { "String too long" }
        if (n > 0x7F) o.write((n shr 8) or 0x80)
        o.write(n and 0xFF)
    }

    companion object {
        private val KNOWN = mapOf(
            0x01010001 to "label",
            0x01010003 to "name",
            0x01010004 to "manageSpaceActivity",
            0x01010006 to "permission",
            0x01010007 to "readPermission",
            0x01010008 to "writePermission",
            0x0101000b to "sharedUserId",
            0x01010012 to "taskAffinity",
            0x01010018 to "authorities",
            0x01010202 to "targetActivity",
            0x0101027f to "backupAgent",
            0x010103a7 to "parentActivityName",
            0x0101057a to "appComponentFactory",
        )
        private val PERMISSION_TAGS = setOf("permission", "permission-group", "permission-tree")
        private val PERMISSION_REFS = setOf("permission", "readPermission", "writePermission")
        private val COMPONENTS =
            setOf("application", "activity", "activity-alias", "service", "receiver", "provider")
        private val CLASS_ATTRS = setOf(
            "name", "targetActivity", "backupAgent", "manageSpaceActivity",
            "parentActivityName", "appComponentFactory",
        )

        /** Renames the package inside resources.arsc so name-based resource lookups still work. */
        fun patchResources(arsc: ByteArray, old: String, new: String): ByteArray {
            require(new.length < 128) { "Package name too long" }
            val out = arsc.copyOf()
            val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            if (out.size < 12 || b.getShort(0).toInt() != 0x0002) return out
            var p = b.getShort(2).toInt()
            while (p + 8 <= out.size) {
                val size = b.getInt(p + 4)
                if (size < 8) break
                if (b.getShort(p).toInt() == 0x0200 && p + 268 <= out.size) {
                    val name = String(out, p + 12, 256, Charsets.UTF_16LE).substringBefore('\u0000')
                    if (name == old) {
                        out.fill(0, p + 12, p + 268)
                        new.toByteArray(Charsets.UTF_16LE).copyInto(out, p + 12)
                    }
                }
                p += size
            }
            return out
        }
    }
}
