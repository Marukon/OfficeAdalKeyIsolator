package io.github.marukon.adalkeyisolator

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

/**
 * Read-only DEX compatibility inspector that parses APK DEX metadata directly
 * via [ZipFile] without loading or executing any external code in-process.
 */
object DexCompatibilityInspector {

    private const val DESC_FACTORY = "Lcom/microsoft/identity/common/crypto/KeyStoreBackedSecretKeyProviderFactory;"
    private const val DESC_ENC_MANAGER = "Lcom/microsoft/identity/common/crypto/AndroidAuthSdkStorageEncryptionManager;"
    private const val DESC_KEYSTORE_PROVIDER = "Lcom/microsoft/identity/common/crypto/KeyStoreBackedSecretKeyProvider;"
    private const val DESC_WRAPPED_PROVIDER = "Lcom/microsoft/identity/common/crypto/AndroidWrappedKeyProvider;"
    private const val DESC_STORAGE_HELPER = "Lcom/microsoft/aad/adal/StorageHelper;"

    private const val DESC_STRING = "Ljava/lang/String;"
    private const val DESC_CONTEXT = "Landroid/content/Context;"

    private val TARGET_CLASS_DESCRIPTORS = setOf(
        DESC_FACTORY,
        DESC_ENC_MANAGER,
        DESC_KEYSTORE_PROVIDER,
        DESC_WRAPPED_PROVIDER,
        DESC_STORAGE_HELPER,
    )

    private val TARGET_DESCRIPTOR_LENGTHS = TARGET_CLASS_DESCRIPTORS.mapTo(HashSet()) { it.length }

    private val CLASSES_DEX_REGEX = Regex("^classes\\d*\\.dex$")

    private const val DEX_HEADER_MIN_SIZE = 112
    private const val ENDIAN_CONSTANT = 0x12345678

    data class InspectionResult(
        val matchedItems: Int,
        val totalItems: Int = 4,
        val variantLabel: String = "",
        val missingDetails: List<String> = emptyList(),
    )

    private enum class ProviderMatch { CTOR, GET_ALIAS, MISSING }

    private class ScanState {
        var readableDexCount = 0
        var hasFactoryCreate = false
        var hasEncManager = false
        var keyStoreProviderMatch = ProviderMatch.MISSING
        var wrappedProviderMatch = ProviderMatch.MISSING
        var hasStorageHelper = false

        fun isStandardComplete(): Boolean =
            hasFactoryCreate &&
                keyStoreProviderMatch == ProviderMatch.CTOR &&
                wrappedProviderMatch == ProviderMatch.CTOR &&
                hasStorageHelper
    }

    fun inspectApkPaths(apkPaths: List<String>): InspectionResult {
        val state = ScanState()
        for (path in apkPaths) {
            if (path.isBlank()) continue
            val file = File(path)
            if (!file.isFile || !file.canRead()) continue
            runCatching {
                ZipFile(file).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory || !CLASSES_DEX_REGEX.matches(entry.name)) continue
                        val dexBytes = runCatching {
                            zip.getInputStream(entry).use { it.readBytes() }
                        }.getOrNull() ?: continue
                        if (scanDexBytes(dexBytes, state)) {
                            state.readableDexCount++
                        }
                        if (state.isStandardComplete()) {
                            return buildResult(state)
                        }
                    }
                }
            }
        }
        return buildResult(state)
    }

    internal fun inspectDexBytesList(dexFiles: List<ByteArray>): InspectionResult {
        val state = ScanState()
        for (dexBytes in dexFiles) {
            if (scanDexBytes(dexBytes, state)) {
                state.readableDexCount++
            }
            if (state.isStandardComplete()) break
        }
        return buildResult(state)
    }

    private fun buildResult(state: ScanState): InspectionResult {
        if (state.readableDexCount == 0) {
            return InspectionResult(
                matchedItems = 0,
                totalItems = 4,
                missingDetails = listOf("无法读取目标 APK 的 DEX 文件"),
            )
        }

        val missing = mutableListOf<String>()
        var matched = 0
        var usedR8Fallback = false

        if (state.hasFactoryCreate || state.hasEncManager) {
            matched++
            if (!state.hasFactoryCreate) usedR8Fallback = true
        } else {
            missing.add("KeyStoreBackedSecretKeyProviderFactory.create / AndroidAuthSdkStorageEncryptionManager")
        }

        when (state.keyStoreProviderMatch) {
            ProviderMatch.CTOR -> matched++
            ProviderMatch.GET_ALIAS -> {
                matched++
                usedR8Fallback = true
            }
            ProviderMatch.MISSING -> missing.add("KeyStoreBackedSecretKeyProvider (ctor / getAlias)")
        }

        when (state.wrappedProviderMatch) {
            ProviderMatch.CTOR -> matched++
            ProviderMatch.GET_ALIAS -> {
                matched++
                usedR8Fallback = true
            }
            ProviderMatch.MISSING -> missing.add("AndroidWrappedKeyProvider (ctor / getAlias)")
        }

        if (state.hasStorageHelper) {
            matched++
        } else {
            missing.add("StorageHelper")
        }

        val variantLabel = when {
            matched < 4 -> "兼容检测不完整 ($matched/4)"
            usedR8Fallback -> "R8 精简签名 (getAlias + KeyStore)"
            else -> "标准 MSAL 签名 (Factory + Ctor + getAlias)"
        }

        return InspectionResult(
            matchedItems = matched,
            totalItems = 4,
            variantLabel = variantLabel,
            missingDetails = missing,
        )
    }

    private fun scanDexBytes(bytes: ByteArray, state: ScanState): Boolean {
        if (bytes.size < DEX_HEADER_MIN_SIZE) return false
        if (bytes[0] != 'd'.code.toByte() ||
            bytes[1] != 'e'.code.toByte() ||
            bytes[2] != 'x'.code.toByte() ||
            bytes[3] != '\n'.code.toByte()
        ) {
            return false
        }

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.getInt(40) != ENDIAN_CONSTANT) return false

        val stringIdsSize = buf.getInt(56)
        val stringIdsOff = buf.getInt(60)
        val typeIdsSize = buf.getInt(64)
        val typeIdsOff = buf.getInt(68)
        val protoIdsSize = buf.getInt(72)
        val protoIdsOff = buf.getInt(76)
        val methodIdsSize = buf.getInt(88)
        val methodIdsOff = buf.getInt(92)
        val classDefsSize = buf.getInt(96)
        val classDefsOff = buf.getInt(100)

        if (!isTableInBounds(bytes.size, stringIdsOff, stringIdsSize, 4) ||
            !isTableInBounds(bytes.size, typeIdsOff, typeIdsSize, 4) ||
            !isTableInBounds(bytes.size, protoIdsOff, protoIdsSize, 12) ||
            !isTableInBounds(bytes.size, methodIdsOff, methodIdsSize, 8) ||
            !isTableInBounds(bytes.size, classDefsOff, classDefsSize, 32)
        ) {
            return false
        }

        val reader = DexReader(
            bytes = bytes,
            buf = buf,
            stringIdsSize = stringIdsSize,
            stringIdsOff = stringIdsOff,
            typeIdsSize = typeIdsSize,
            typeIdsOff = typeIdsOff,
            protoIdsSize = protoIdsSize,
            protoIdsOff = protoIdsOff,
            methodIdsSize = methodIdsSize,
            methodIdsOff = methodIdsOff,
        )

        for (i in 0 until classDefsSize) {
            val classDefOff = classDefsOff + i * 32
            val classIdx = buf.getInt(classDefOff)
            val descriptor = reader.readTargetClassDescriptor(classIdx) ?: continue
            val classDataOff = buf.getInt(classDefOff + 24)

            when (descriptor) {
                DESC_ENC_MANAGER -> state.hasEncManager = true
                DESC_STORAGE_HELPER -> state.hasStorageHelper = true
                DESC_FACTORY -> {
                    if (!state.hasFactoryCreate && classDataOff > 0) {
                        val methods = reader.readDeclaredMethods(classDataOff)
                        if (methods.any { m ->
                                m.name == "create" &&
                                    m.paramTypes.size == 3 &&
                                    m.paramTypes[0] == DESC_STRING &&
                                    m.paramTypes[1] == DESC_STRING &&
                                    m.paramTypes[2] == DESC_CONTEXT
                            }
                        ) {
                            state.hasFactoryCreate = true
                        }
                    }
                }
                DESC_KEYSTORE_PROVIDER -> {
                    if (state.keyStoreProviderMatch != ProviderMatch.CTOR && classDataOff > 0) {
                        val match = evaluateProviderMethods(
                            methods = reader.readDeclaredMethods(classDataOff),
                            ctorMatcher = { params ->
                                params.size >= 2 &&
                                    params[0] == DESC_CONTEXT &&
                                    params[1] == DESC_STRING
                            },
                        )
                        state.keyStoreProviderMatch = bestMatch(state.keyStoreProviderMatch, match)
                    }
                }
                DESC_WRAPPED_PROVIDER -> {
                    if (state.wrappedProviderMatch != ProviderMatch.CTOR && classDataOff > 0) {
                        val match = evaluateProviderMethods(
                            methods = reader.readDeclaredMethods(classDataOff),
                            ctorMatcher = { params -> params.firstOrNull() == DESC_STRING },
                        )
                        state.wrappedProviderMatch = bestMatch(state.wrappedProviderMatch, match)
                    }
                }
            }
        }
        return true
    }

    private fun bestMatch(current: ProviderMatch, candidate: ProviderMatch): ProviderMatch = when {
        current == ProviderMatch.CTOR || candidate == ProviderMatch.CTOR -> ProviderMatch.CTOR
        current == ProviderMatch.GET_ALIAS || candidate == ProviderMatch.GET_ALIAS -> ProviderMatch.GET_ALIAS
        else -> ProviderMatch.MISSING
    }

    private fun evaluateProviderMethods(
        methods: List<MethodSignature>,
        ctorMatcher: (List<String>) -> Boolean,
    ): ProviderMatch {
        if (methods.any { it.name == "<init>" && ctorMatcher(it.paramTypes) }) {
            return ProviderMatch.CTOR
        }
        val hasGetAlias = methods.any {
            it.name == "getAlias" && it.paramTypes.isEmpty() && it.returnType == DESC_STRING
        }
        return if (hasGetAlias) ProviderMatch.GET_ALIAS else ProviderMatch.MISSING
    }

    private fun isTableInBounds(fileSize: Int, offset: Int, count: Int, itemSize: Int): Boolean {
        if (count < 0) return false
        if (count == 0) return true
        if (offset < 0 || offset > fileSize) return false
        val end = offset.toLong() + count.toLong() * itemSize.toLong()
        return end <= fileSize.toLong()
    }

    private data class MethodSignature(
        val name: String,
        val returnType: String,
        val paramTypes: List<String>,
    )

    private class DexReader(
        private val bytes: ByteArray,
        private val buf: ByteBuffer,
        private val stringIdsSize: Int,
        private val stringIdsOff: Int,
        private val typeIdsSize: Int,
        private val typeIdsOff: Int,
        private val protoIdsSize: Int,
        private val protoIdsOff: Int,
        private val methodIdsSize: Int,
        private val methodIdsOff: Int,
    ) {
        private var cursor = 0

        fun readTargetClassDescriptor(typeIdx: Int): String? {
            if (typeIdx < 0 || typeIdx >= typeIdsSize) return null
            val descriptorIdx = buf.getInt(typeIdsOff + typeIdx * 4)
            if (descriptorIdx < 0 || descriptorIdx >= stringIdsSize) return null
            val stringDataOff = buf.getInt(stringIdsOff + descriptorIdx * 4)
            if (stringDataOff < 0 || stringDataOff >= bytes.size) return null

            cursor = stringDataOff
            val utf16Size = readUleb128()
            if (utf16Size !in TARGET_DESCRIPTOR_LENGTHS) return null
            val decoded = readNullTerminatedUtf8() ?: return null
            return if (decoded in TARGET_CLASS_DESCRIPTORS) decoded else null
        }

        fun readDeclaredMethods(classDataOff: Int): List<MethodSignature> {
            if (classDataOff <= 0 || classDataOff >= bytes.size) return emptyList()
            cursor = classDataOff

            val staticFieldsSize = readUleb128()
            val instanceFieldsSize = readUleb128()
            val directMethodsSize = readUleb128()
            val virtualMethodsSize = readUleb128()
            if (staticFieldsSize < 0 || instanceFieldsSize < 0 || directMethodsSize < 0 || virtualMethodsSize < 0) {
                return emptyList()
            }

            repeat(staticFieldsSize) {
                if (readUleb128() < 0 || readUleb128() < 0) return emptyList()
            }
            repeat(instanceFieldsSize) {
                if (readUleb128() < 0 || readUleb128() < 0) return emptyList()
            }

            val result = ArrayList<MethodSignature>(minOf(directMethodsSize + virtualMethodsSize, 64))
            var methodIdx = 0
            repeat(directMethodsSize) {
                val diff = readUleb128()
                val access = readUleb128()
                val codeOff = readUleb128()
                if (diff < 0 || access < 0 || codeOff < 0) return result
                methodIdx += diff
                readMethodSignature(methodIdx)?.let(result::add)
            }

            methodIdx = 0
            repeat(virtualMethodsSize) {
                val diff = readUleb128()
                val access = readUleb128()
                val codeOff = readUleb128()
                if (diff < 0 || access < 0 || codeOff < 0) return result
                methodIdx += diff
                readMethodSignature(methodIdx)?.let(result::add)
            }

            return result
        }

        private fun readMethodSignature(methodIdx: Int): MethodSignature? {
            if (methodIdx < 0 || methodIdx >= methodIdsSize) return null
            val off = methodIdsOff + methodIdx * 8
            val protoIdx = buf.getShort(off + 2).toInt() and 0xFFFF
            val nameIdx = buf.getInt(off + 4)

            val name = readString(nameIdx) ?: return null
            if (protoIdx >= protoIdsSize) return null
            val protoOff = protoIdsOff + protoIdx * 12
            val returnTypeIdx = buf.getInt(protoOff + 4)
            val parametersOff = buf.getInt(protoOff + 8)

            val returnType = readTypeDescriptor(returnTypeIdx) ?: return null
            val paramTypes = if (parametersOff == 0) {
                emptyList()
            } else {
                readTypeList(parametersOff) ?: return null
            }
            return MethodSignature(name = name, returnType = returnType, paramTypes = paramTypes)
        }

        private fun readTypeList(offset: Int): List<String>? {
            if (offset < 0 || offset + 4 > bytes.size) return null
            val size = buf.getInt(offset)
            if (size < 0) return null
            val end = offset.toLong() + 4L + size.toLong() * 2L
            if (end > bytes.size.toLong()) return null
            val list = ArrayList<String>(size)
            for (i in 0 until size) {
                val typeIdx = buf.getShort(offset + 4 + i * 2).toInt() and 0xFFFF
                val desc = readTypeDescriptor(typeIdx) ?: return null
                list.add(desc)
            }
            return list
        }

        private fun readTypeDescriptor(typeIdx: Int): String? {
            if (typeIdx < 0 || typeIdx >= typeIdsSize) return null
            val descriptorIdx = buf.getInt(typeIdsOff + typeIdx * 4)
            return readString(descriptorIdx)
        }

        private fun readString(stringIdx: Int): String? {
            if (stringIdx < 0 || stringIdx >= stringIdsSize) return null
            val stringDataOff = buf.getInt(stringIdsOff + stringIdx * 4)
            if (stringDataOff < 0 || stringDataOff >= bytes.size) return null
            val savedCursor = cursor
            cursor = stringDataOff
            val utf16Size = readUleb128()
            val decoded = if (utf16Size >= 0) readNullTerminatedUtf8() else null
            cursor = savedCursor
            return decoded
        }

        private fun readNullTerminatedUtf8(): String? {
            val start = cursor
            var end = start
            while (end < bytes.size && bytes[end] != 0.toByte()) {
                end++
            }
            if (end >= bytes.size) return null
            cursor = end + 1
            return String(bytes, start, end - start, StandardCharsets.UTF_8)
        }

        private fun readUleb128(): Int {
            var result = 0
            var shift = 0
            for (i in 0 until 5) {
                if (cursor >= bytes.size) return -1
                val byte = bytes[cursor++].toInt() and 0xFF
                result = result or ((byte and 0x7F) shl shift)
                if ((byte and 0x80) == 0) {
                    return if (result < 0) -1 else result
                }
                shift += 7
            }
            return -1
        }
    }
}
