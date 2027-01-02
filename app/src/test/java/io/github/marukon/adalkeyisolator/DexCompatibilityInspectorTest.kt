package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DexCompatibilityInspectorTest {

    @Test
    fun standardMsalApkMatchesAllFourChecks() {
        val dex = buildMinimalDex(
            listOf(
                SyntheticClass(
                    descriptor = "Lcom/microsoft/identity/common/crypto/KeyStoreBackedSecretKeyProviderFactory;",
                    directMethods = listOf(
                        SyntheticMethod(
                            name = "create",
                            returnType = "Ljava/lang/Object;",
                            paramTypes = listOf("Ljava/lang/String;", "Ljava/lang/String;", "Landroid/content/Context;"),
                        )
                    ),
                ),
                SyntheticClass(
                    descriptor = "Lcom/microsoft/identity/common/crypto/KeyStoreBackedSecretKeyProvider;",
                    directMethods = listOf(
                        SyntheticMethod(
                            name = "<init>",
                            returnType = "V",
                            paramTypes = listOf("Landroid/content/Context;", "Ljava/lang/String;"),
                        )
                    ),
                ),
                SyntheticClass(
                    descriptor = "Lcom/microsoft/identity/common/crypto/AndroidWrappedKeyProvider;",
                    directMethods = listOf(
                        SyntheticMethod(
                            name = "<init>",
                            returnType = "V",
                            paramTypes = listOf("Ljava/lang/String;", "Landroid/content/Context;"),
                        )
                    ),
                ),
                SyntheticClass(
                    descriptor = "Lcom/microsoft/aad/adal/StorageHelper;",
                ),
            )
        )

        val apk = createTempApk(mapOf("classes.dex" to dex))
        try {
            val result = DexCompatibilityInspector.inspectApkPaths(listOf(apk.absolutePath))
            assertEquals(4, result.matchedItems)
            assertEquals(4, result.totalItems)
            assertTrue(result.missingDetails.isEmpty())
            assertEquals("标准 MSAL 签名 (Factory + Ctor + getAlias)", result.variantLabel)
        } finally {
            apk.delete()
        }
    }

    @Test
    fun r8FallbackAcrossSplitDexMatchesAllFourChecks() {
        val dex1 = buildMinimalDex(
            listOf(
                SyntheticClass(
                    descriptor = "Lcom/microsoft/identity/common/crypto/AndroidAuthSdkStorageEncryptionManager;",
                ),
                SyntheticClass(
                    descriptor = "Lcom/microsoft/identity/common/crypto/KeyStoreBackedSecretKeyProvider;",
                    virtualMethods = listOf(
                        SyntheticMethod(name = "getAlias", returnType = "Ljava/lang/String;", paramTypes = emptyList())
                    ),
                ),
            )
        )
        val dex2 = buildMinimalDex(
            listOf(
                SyntheticClass(
                    descriptor = "Lcom/microsoft/identity/common/crypto/AndroidWrappedKeyProvider;",
                    virtualMethods = listOf(
                        SyntheticMethod(name = "getAlias", returnType = "Ljava/lang/String;", paramTypes = emptyList())
                    ),
                ),
                SyntheticClass(
                    descriptor = "Lcom/microsoft/aad/adal/StorageHelper;",
                ),
            )
        )

        val apk = createTempApk(mapOf("classes.dex" to dex1, "classes2.dex" to dex2))
        try {
            val result = DexCompatibilityInspector.inspectApkPaths(listOf(apk.absolutePath))
            assertEquals(4, result.matchedItems)
            assertTrue(result.missingDetails.isEmpty())
            assertEquals("R8 精简签名 (getAlias + KeyStore)", result.variantLabel)
        } finally {
            apk.delete()
        }
    }

    @Test
    fun missingClassesReportPartialMatchAndMissingDetails() {
        val dex = buildMinimalDex(
            listOf(
                SyntheticClass(descriptor = "Lcom/microsoft/aad/adal/StorageHelper;"),
            )
        )
        val result = DexCompatibilityInspector.inspectDexBytesList(listOf(dex))
        assertEquals(1, result.matchedItems)
        assertEquals(3, result.missingDetails.size)
        assertEquals("兼容检测不完整 (1/4)", result.variantLabel)
    }

    @Test
    fun malformedOrMissingApkFailsSafely() {
        val missingResult = DexCompatibilityInspector.inspectApkPaths(listOf("/nonexistent/fake.apk"))
        assertEquals(0, missingResult.matchedItems)
        assertTrue(missingResult.missingDetails.isNotEmpty())

        val malformedResult = DexCompatibilityInspector.inspectDexBytesList(listOf(ByteArray(32) { 0x42 }))
        assertEquals(0, malformedResult.matchedItems)
        assertTrue(malformedResult.missingDetails.isNotEmpty())
    }

    private data class SyntheticMethod(
        val name: String,
        val returnType: String,
        val paramTypes: List<String>,
    )

    private data class SyntheticClass(
        val descriptor: String,
        val directMethods: List<SyntheticMethod> = emptyList(),
        val virtualMethods: List<SyntheticMethod> = emptyList(),
    )

    private fun createTempApk(entries: Map<String, ByteArray>): File {
        val file = File.createTempFile("office-compat-test-", ".apk")
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return file
    }

    /**
     * Builds a valid minimal little-endian DEX 035 binary containing the specified classes and methods.
     */
    private fun buildMinimalDex(classes: List<SyntheticClass>): ByteArray {
        val stringSet = LinkedHashSet<String>()
        val typeSet = LinkedHashSet<String>()
        val protoList = mutableListOf<Pair<String, List<String>>>()
        val protoIndex = LinkedHashMap<Pair<String, List<String>>, Int>()

        fun addString(s: String) {
            stringSet.add(s)
        }
        fun addType(t: String) {
            addString(t)
            typeSet.add(t)
        }
        fun addProto(ret: String, params: List<String>): Int {
            addType(ret)
            params.forEach(::addType)
            val key = ret to params
            return protoIndex.getOrPut(key) {
                addString("V") // shorty placeholder
                val idx = protoList.size
                protoList.add(key)
                idx
            }
        }

        for (c in classes) {
            addType(c.descriptor)
            for (m in c.directMethods + c.virtualMethods) {
                addString(m.name)
                addProto(m.returnType, m.paramTypes)
            }
        }

        val strings = stringSet.toList().sorted()
        val stringIdx = strings.withIndex().associate { it.value to it.index }
        val types = typeSet.toList().sorted()
        val typeIdx = types.withIndex().associate { it.value to it.index }

        data class MethodKey(val classIdx: Int, val protoIdx: Int, val nameIdx: Int)
        val methodKeys = mutableListOf<MethodKey>()
        val methodIdxMap = LinkedHashMap<MethodKey, Int>()
        for (c in classes) {
            val cIdx = typeIdx.getValue(c.descriptor)
            for (m in c.directMethods + c.virtualMethods) {
                val key = MethodKey(
                    classIdx = cIdx,
                    protoIdx = protoIndex.getValue(m.returnType to m.paramTypes),
                    nameIdx = stringIdx.getValue(m.name),
                )
                if (key !in methodIdxMap) {
                    methodIdxMap[key] = methodKeys.size
                    methodKeys.add(key)
                }
            }
        }

        val headerSize = 112
        val stringIdsOff = headerSize
        val typeIdsOff = stringIdsOff + strings.size * 4
        val protoIdsOff = typeIdsOff + types.size * 4
        val methodIdsOff = protoIdsOff + protoList.size * 12
        val classDefsOff = methodIdsOff + methodKeys.size * 8
        val dataStart = classDefsOff + classes.size * 32

        val dataOut = ByteArrayOutputStream()
        fun currentDataOff(): Int = dataStart + dataOut.size()
        fun align4() {
            while (currentDataOff() % 4 != 0) dataOut.write(0)
        }
        fun writeUleb128(value: Int) {
            var v = value
            do {
                var b = v and 0x7F
                v = v ushr 7
                if (v != 0) b = b or 0x80
                dataOut.write(b)
            } while (v != 0)
        }

        // Write string_data_items
        val stringDataOffs = IntArray(strings.size)
        for (i in strings.indices) {
            stringDataOffs[i] = currentDataOff()
            val utf8 = strings[i].toByteArray(StandardCharsets.UTF_8)
            writeUleb128(strings[i].length)
            dataOut.write(utf8)
            dataOut.write(0)
        }

        // Write parameter type_lists
        val protoParamOffs = IntArray(protoList.size)
        for (i in protoList.indices) {
            val params = protoList[i].second
            if (params.isEmpty()) {
                protoParamOffs[i] = 0
            } else {
                align4()
                protoParamOffs[i] = currentDataOff()
                val tlBuf = ByteBuffer.allocate(4 + params.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                tlBuf.putInt(params.size)
                for (p in params) {
                    tlBuf.putShort(typeIdx.getValue(p).toShort())
                }
                dataOut.write(tlBuf.array())
            }
        }

        // Write class_data_items
        val classDataOffs = IntArray(classes.size)
        for (i in classes.indices) {
            val c = classes[i]
            if (c.directMethods.isEmpty() && c.virtualMethods.isEmpty()) {
                classDataOffs[i] = 0
                continue
            }
            classDataOffs[i] = currentDataOff()
            writeUleb128(0) // static_fields_size
            writeUleb128(0) // instance_fields_size
            writeUleb128(c.directMethods.size)
            writeUleb128(c.virtualMethods.size)

            val cIdx = typeIdx.getValue(c.descriptor)
            val directIndices = c.directMethods.map { m ->
                methodIdxMap.getValue(MethodKey(cIdx, protoIndex.getValue(m.returnType to m.paramTypes), stringIdx.getValue(m.name)))
            }.sorted()
            var prev = 0
            for (idx in directIndices) {
                writeUleb128(idx - prev)
                writeUleb128(0) // access_flags
                writeUleb128(0) // code_off
                prev = idx
            }

            val virtualIndices = c.virtualMethods.map { m ->
                methodIdxMap.getValue(MethodKey(cIdx, protoIndex.getValue(m.returnType to m.paramTypes), stringIdx.getValue(m.name)))
            }.sorted()
            prev = 0
            for (idx in virtualIndices) {
                writeUleb128(idx - prev)
                writeUleb128(0) // access_flags
                writeUleb128(0) // code_off
                prev = idx
            }
        }

        val dataBytes = dataOut.toByteArray()
        val totalSize = dataStart + dataBytes.size
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)

        // Header
        out.put("dex\n035\u0000".toByteArray(StandardCharsets.US_ASCII))
        out.putInt(32, totalSize)
        out.putInt(36, headerSize)
        out.putInt(40, 0x12345678)
        out.putInt(56, strings.size)
        out.putInt(60, stringIdsOff)
        out.putInt(64, types.size)
        out.putInt(68, typeIdsOff)
        out.putInt(72, protoList.size)
        out.putInt(76, protoIdsOff)
        out.putInt(88, methodKeys.size)
        out.putInt(92, methodIdsOff)
        out.putInt(96, classes.size)
        out.putInt(100, classDefsOff)

        // string_ids
        out.position(stringIdsOff)
        for (off in stringDataOffs) out.putInt(off)

        // type_ids
        out.position(typeIdsOff)
        for (t in types) out.putInt(stringIdx.getValue(t))

        // proto_ids
        out.position(protoIdsOff)
        val shortyIdx = stringIdx["V"] ?: 0
        for (i in protoList.indices) {
            out.putInt(shortyIdx)
            out.putInt(typeIdx.getValue(protoList[i].first))
            out.putInt(protoParamOffs[i])
        }

        // method_ids
        out.position(methodIdsOff)
        for (mk in methodKeys) {
            out.putShort(mk.classIdx.toShort())
            out.putShort(mk.protoIdx.toShort())
            out.putInt(mk.nameIdx)
        }

        // class_defs
        out.position(classDefsOff)
        for (i in classes.indices) {
            out.putInt(typeIdx.getValue(classes[i].descriptor))
            out.putInt(0) // access_flags
            out.putInt(-1) // superclass_idx
            out.putInt(0) // interfaces_off
            out.putInt(-1) // source_file_idx
            out.putInt(0) // annotations_off
            out.putInt(classDataOffs[i])
            out.putInt(0) // static_values_off
        }

        // data section
        out.position(dataStart)
        out.put(dataBytes)

        return out.array()
    }
}
