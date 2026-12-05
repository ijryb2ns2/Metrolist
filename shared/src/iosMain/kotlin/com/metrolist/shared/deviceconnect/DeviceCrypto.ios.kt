package com.metrolist.shared.deviceconnect

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreCrypto.CCCrypt
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCOptionECBMode
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFNumberCreate
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFNumberIntType
import platform.Security.SecKeyCopyExternalRepresentation
import platform.Security.SecKeyCopyKeyExchangeResult
import platform.Security.SecKeyCopyPublicKey
import platform.Security.SecKeyCreateRandomKey
import platform.Security.SecKeyCreateWithData
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecSuccess
import platform.Security.kSecAttrKeyClass
import platform.Security.kSecAttrKeyClassPrivate
import platform.Security.kSecAttrKeyClassPublic
import platform.Security.kSecAttrKeySizeInBits
import platform.Security.kSecAttrKeyType
import platform.Security.kSecAttrKeyTypeECSECPrimeRandom
import platform.Security.kSecKeyAlgorithmECDHKeyExchangeStandard
import platform.Security.kSecRandomDefault

private const val GCM_IV_BYTES = 12
private const val GCM_TAG_BYTES = 16
private const val AES_BLOCK_BYTES = 16
private const val P256_KEY_BITS = 256

@OptIn(ExperimentalForeignApi::class)
actual object DeviceCrypto {
    actual fun generateEcKeyPair(): EcKeyPair {
        val privateKey =
            withKeyAttributes(keyClass = null) { attributes ->
                SecKeyCreateRandomKey(attributes, null)
            } ?: error("Security.framework could not generate a P-256 key pair")
        try {
            val publicKey = SecKeyCopyPublicKey(privateKey) ?: error("Security.framework could not copy the P-256 public key")
            try {
                val publicPoint = secKeyExternalBytes(publicKey)
                require(publicPoint.size == 65 && publicPoint[0] == 0x04.toByte()) {
                    "Unexpected P-256 public-key representation"
                }
                val privateRepresentation = secKeyExternalBytes(privateKey)
                require(privateRepresentation.size >= 32) { "Unexpected P-256 private-key representation" }
                val scalar = privateRepresentation.copyOfRange(privateRepresentation.size - 32, privateRepresentation.size)
                return EcKeyPair(
                    publicKeyUncompressed = encodeP256PublicKey(publicPoint),
                    privateKeyPkcs8 = encodeP256PrivateKey(scalar, publicPoint),
                )
            } finally {
                CFRelease(publicKey)
            }
        } finally {
            CFRelease(privateKey)
        }
    }

    actual fun deriveSharedSecret(
        privateKeyPkcs8: ByteArray,
        peerPublicUncompressed: ByteArray,
    ): ByteArray {
        val (scalar, publicPoint) = decodeP256PrivateKey(privateKeyPkcs8)
        val peerPoint = decodeP256PublicKey(peerPublicUncompressed)
        val privateRepresentation = publicPoint + scalar
        val privateKey =
            withKeyAttributes(kSecAttrKeyClassPrivate) { attributes ->
                val data = cfData(privateRepresentation)
                try {
                    SecKeyCreateWithData(data, attributes, null)
                } finally {
                    CFRelease(data)
                }
            } ?: throw IllegalArgumentException("Invalid P-256 private key")
        val publicKey =
            withKeyAttributes(kSecAttrKeyClassPublic) { attributes ->
                val data = cfData(peerPoint)
                try {
                    SecKeyCreateWithData(data, attributes, null)
                } finally {
                    CFRelease(data)
                }
            } ?: run {
                CFRelease(privateKey)
                throw IllegalArgumentException("Invalid P-256 peer public key")
            }
        try {
            val secret =
                SecKeyCopyKeyExchangeResult(
                    privateKey,
                    kSecKeyAlgorithmECDHKeyExchangeStandard,
                    publicKey,
                    null,
                    null,
                ) ?: throw IllegalArgumentException("P-256 ECDH key agreement failed")
            try {
                return cfDataBytes(secret)
            } finally {
                CFRelease(secret)
            }
        } finally {
            CFRelease(publicKey)
            CFRelease(privateKey)
        }
    }

    actual fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray?,
        info: ByteArray,
    ): ByteArray {
        val prk = hmacSha256(salt ?: ByteArray(CC_SHA256_DIGEST_LENGTH), ikm)
        return hmacSha256(prk, info + byteArrayOf(1))
    }

    actual fun aesGcmEncrypt(
        key: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        requireAesKey(key)
        val iv = secureRandomBytes(GCM_IV_BYTES)
        val hashSubkey = aesEncryptBlock(key, ByteArray(AES_BLOCK_BYTES))
        val initialCounter = gcmInitialCounter(iv)
        val ciphertext = gcmCtr(key, initialCounter, plaintext)
        val tag = xorBytes(aesEncryptBlock(key, initialCounter), ghash(hashSubkey, associatedData, ciphertext))
        return iv + ciphertext + tag
    }

    actual fun aesGcmDecrypt(
        key: ByteArray,
        data: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        requireAesKey(key)
        require(data.size >= GCM_IV_BYTES + GCM_TAG_BYTES) { "ciphertext too short" }
        val iv = data.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = data.copyOfRange(GCM_IV_BYTES, data.size - GCM_TAG_BYTES)
        val suppliedTag = data.copyOfRange(data.size - GCM_TAG_BYTES, data.size)
        val initialCounter = gcmInitialCounter(iv)
        val hashSubkey = aesEncryptBlock(key, ByteArray(AES_BLOCK_BYTES))
        val expectedTag = xorBytes(aesEncryptBlock(key, initialCounter), ghash(hashSubkey, associatedData, ciphertext))
        require(constantTimeEquals(suppliedTag, expectedTag)) { "AES-GCM authentication failed" }
        return gcmCtr(key, initialCounter, ciphertext)
    }

    actual fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val result = ByteArray(CC_SHA256_DIGEST_LENGTH)
        key.usePinned { pinnedKey ->
            data.usePinned { pinnedData ->
                result.usePinned { pinnedResult ->
                    CCHmac(
                        algorithm = kCCHmacAlgSHA256,
                        key = if (key.isEmpty()) null else pinnedKey.addressOf(0),
                        keyLength = key.size.toULong(),
                        data = if (data.isEmpty()) null else pinnedData.addressOf(0),
                        dataLength = data.size.toULong(),
                        macOut = pinnedResult.addressOf(0),
                    )
                }
            }
        }
        return result
    }

    actual fun sha256(data: ByteArray): ByteArray {
        val result = ByteArray(CC_SHA256_DIGEST_LENGTH)
        data.usePinned { pinnedData ->
            result.usePinned { pinnedResult ->
                check(
                    CC_SHA256(
                        data = if (data.isEmpty()) null else pinnedData.addressOf(0),
                        len = data.size.toUInt(),
                        md = pinnedResult.addressOf(0).reinterpret(),
                    ) != null,
                )
            }
        }
        return result
    }

    actual fun secureRandomBytes(n: Int): ByteArray {
        require(n >= 0)
        val bytes = ByteArray(n)
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                check(SecRandomCopyBytes(kSecRandomDefault, n.toULong(), pinned.addressOf(0)) == errSecSuccess)
            }
        }
        return bytes
    }
}

@OptIn(ExperimentalForeignApi::class)
private inline fun <T> withKeyAttributes(
    keyClass: platform.CoreFoundation.CFStringRef?,
    block: (CFDictionaryRef) -> T,
): T {
    val attributes =
        CFDictionaryCreateMutable(
            allocator = null,
            capacity = (if (keyClass == null) 2 else 3).toLong(),
            keyCallBacks = null,
            valueCallBacks = null,
        ) ?: error("Could not create Security.framework key attributes")
    val bits = memScoped {
        val value = alloc<IntVar>()
        value.value = P256_KEY_BITS
        CFNumberCreate(null, kCFNumberIntType, value.ptr)
    } ?: run {
        CFRelease(attributes)
        error("Could not create P-256 key-size attribute")
    }
    try {
        CFDictionarySetValue(attributes, kSecAttrKeyType, kSecAttrKeyTypeECSECPrimeRandom)
        CFDictionarySetValue(attributes, kSecAttrKeySizeInBits, bits)
        keyClass?.let { CFDictionarySetValue(attributes, kSecAttrKeyClass, it) }
        return block(attributes)
    } finally {
        CFRelease(bits)
        CFRelease(attributes)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun cfData(bytes: ByteArray): platform.CoreFoundation.CFDataRef =
    checkNotNull(
        bytes.usePinned { pinned ->
            CFDataCreate(
                allocator = null,
                bytes = if (bytes.isEmpty()) null else pinned.addressOf(0).reinterpret(),
                length = bytes.size.toLong(),
            )
        },
    ) { "Could not allocate Security.framework key data" }

@OptIn(ExperimentalForeignApi::class)
private fun cfDataBytes(data: platform.CoreFoundation.CFDataRef): ByteArray {
    val length = CFDataGetLength(data).toInt()
    if (length == 0) return byteArrayOf()
    val bytes = CFDataGetBytePtr(data) ?: error("Security.framework returned empty key data")
    return bytes.readBytes(length)
}

@OptIn(ExperimentalForeignApi::class)
private fun secKeyExternalBytes(key: platform.Security.SecKeyRef): ByteArray {
    val data = SecKeyCopyExternalRepresentation(key, null) ?: error("Security.framework could not export an EC key")
    return try {
        cfDataBytes(data)
    } finally {
        CFRelease(data)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun aesEncryptBlock(
    key: ByteArray,
    block: ByteArray,
): ByteArray {
    requireAesKey(key)
    require(block.size == AES_BLOCK_BYTES)
    val output = ByteArray(AES_BLOCK_BYTES)
    memScoped {
        val moved = alloc<ULongVar>()
        key.usePinned { pinnedKey ->
            block.usePinned { pinnedInput ->
                output.usePinned { pinnedOutput ->
                    val status =
                        CCCrypt(
                            op = kCCEncrypt,
                            alg = kCCAlgorithmAES,
                            options = kCCOptionECBMode,
                            key = pinnedKey.addressOf(0),
                            keyLength = key.size.toULong(),
                            iv = null,
                            dataIn = pinnedInput.addressOf(0),
                            dataInLength = AES_BLOCK_BYTES.toULong(),
                            dataOut = pinnedOutput.addressOf(0),
                            dataOutAvailable = AES_BLOCK_BYTES.toULong(),
                            dataOutMoved = moved.ptr,
                        )
                    check(status == 0 && moved.value == AES_BLOCK_BYTES.toULong()) {
                        "CommonCrypto AES block operation failed (status=$status)"
                    }
                }
            }
        }
    }
    return output
}

private fun requireAesKey(key: ByteArray) {
    require(key.size == 16 || key.size == 24 || key.size == 32) { "AES key must contain 16, 24, or 32 bytes" }
}

private fun gcmInitialCounter(iv: ByteArray): ByteArray {
    require(iv.size == GCM_IV_BYTES)
    return iv + byteArrayOf(0, 0, 0, 1)
}

private fun gcmCtr(
    key: ByteArray,
    initialCounter: ByteArray,
    input: ByteArray,
): ByteArray {
    val output = ByteArray(input.size)
    val counter = initialCounter.copyOf()
    var offset = 0
    while (offset < input.size) {
        incrementCounter32(counter)
        val stream = aesEncryptBlock(key, counter)
        val length = minOf(AES_BLOCK_BYTES, input.size - offset)
        for (index in 0 until length) output[offset + index] = (input[offset + index].toInt() xor stream[index].toInt()).toByte()
        offset += length
    }
    return output
}

private fun incrementCounter32(counter: ByteArray) {
    for (index in counter.lastIndex downTo counter.size - 4) {
        val next = ((counter[index].toInt() and 0xff) + 1) and 0xff
        counter[index] = next.toByte()
        if (next != 0) return
    }
}

private fun ghash(
    hashSubkey: ByteArray,
    associatedData: ByteArray,
    ciphertext: ByteArray,
): ByteArray {
    require(hashSubkey.size == AES_BLOCK_BYTES)
    var accumulator = ByteArray(AES_BLOCK_BYTES)
    fun update(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val block = ByteArray(AES_BLOCK_BYTES)
            val length = minOf(AES_BLOCK_BYTES, bytes.size - offset)
            bytes.copyInto(block, destinationOffset = 0, startIndex = offset, endIndex = offset + length)
            accumulator = multiplyGf128(xorBytes(accumulator, block), hashSubkey)
            offset += length
        }
    }
    update(associatedData)
    update(ciphertext)
    val lengthBlock = ByteArray(AES_BLOCK_BYTES)
    writeBigEndianBitLength(associatedData.size, lengthBlock, 0)
    writeBigEndianBitLength(ciphertext.size, lengthBlock, 8)
    return multiplyGf128(xorBytes(accumulator, lengthBlock), hashSubkey)
}

private fun writeBigEndianBitLength(
    byteLength: Int,
    destination: ByteArray,
    offset: Int,
) {
    val bits = byteLength.toULong() * 8uL
    for (index in 0 until 8) destination[offset + 7 - index] = (bits shr (index * 8)).toByte()
}

private fun multiplyGf128(
    x: ByteArray,
    y: ByteArray,
): ByteArray {
    val product = ByteArray(AES_BLOCK_BYTES)
    val factor = y.copyOf()
    for (bit in 0 until 128) {
        val set = (x[bit / 8].toInt() ushr (7 - bit % 8)) and 1
        if (set != 0) {
            for (index in product.indices) product[index] = (product[index].toInt() xor factor[index].toInt()).toByte()
        }
        val leastSignificantBit = factor.last().toInt() and 1
        for (index in factor.lastIndex downTo 0) {
            val previousHighBit = if (index == 0) 0 else (factor[index - 1].toInt() and 1) shl 7
            factor[index] = (((factor[index].toInt() and 0xff) ushr 1) or previousHighBit).toByte()
        }
        if (leastSignificantBit != 0) factor[0] = (factor[0].toInt() xor 0xe1).toByte()
    }
    return product
}

private fun xorBytes(
    left: ByteArray,
    right: ByteArray,
): ByteArray {
    require(left.size == right.size)
    return ByteArray(left.size) { index -> (left[index].toInt() xor right[index].toInt()).toByte() }
}

private fun constantTimeEquals(
    left: ByteArray,
    right: ByteArray,
): Boolean {
    if (left.size != right.size) return false
    var difference = 0
    for (index in left.indices) difference = difference or (left[index].toInt() xor right[index].toInt())
    return difference == 0
}

private fun encodeP256PublicKey(point: ByteArray): ByteArray {
    require(point.size == 65 && point[0] == 0x04.toByte())
    val algorithm = derSequence(derOid(EC_PUBLIC_KEY_OID) + derOid(P256_OID))
    return derSequence(algorithm + der(0x03, byteArrayOf(0) + point))
}

private fun decodeP256PublicKey(x509: ByteArray): ByteArray {
    val outer = readDerRoot(x509, expectedTag = 0x30)
    val outerFields = readDerChildren(outer.content)
    require(outerFields.size == 2 && outerFields[0].tag == 0x30 && outerFields[1].tag == 0x03) {
        "Invalid P-256 SubjectPublicKeyInfo"
    }
    val algorithm = readDerChildren(outerFields[0].content)
    require(algorithm.size == 2 && algorithm[0].tag == 0x06 && algorithm[1].tag == 0x06)
    require(algorithm[0].content.contentEquals(EC_PUBLIC_KEY_OID) && algorithm[1].content.contentEquals(P256_OID)) {
        "Unsupported EC public-key algorithm"
    }
    val bitString = outerFields[1].content
    require(bitString.size == 66 && bitString[0] == 0.toByte()) { "Invalid P-256 public-key bit string" }
    val point = bitString.copyOfRange(1, bitString.size)
    require(point[0] == 0x04.toByte()) { "P-256 public key must be uncompressed" }
    return point
}

private fun encodeP256PrivateKey(
    scalar: ByteArray,
    publicPoint: ByteArray,
): ByteArray {
    require(scalar.size == 32 && publicPoint.size == 65)
    val sec1 =
        derSequence(
            der(0x02, byteArrayOf(1)) +
                der(0x04, scalar) +
                der(0xa0, derOid(P256_OID)) +
                der(0xa1, der(0x03, byteArrayOf(0) + publicPoint)),
        )
    val algorithm = derSequence(derOid(EC_PUBLIC_KEY_OID) + derOid(P256_OID))
    return derSequence(der(0x02, byteArrayOf(0)) + algorithm + der(0x04, sec1))
}

private fun decodeP256PrivateKey(pkcs8: ByteArray): Pair<ByteArray, ByteArray> {
    val outer = readDerRoot(pkcs8, expectedTag = 0x30)
    val fields = readDerChildren(outer.content)
    require(fields.size == 3 && fields[0].tag == 0x02 && fields[1].tag == 0x30 && fields[2].tag == 0x04) {
        "Invalid P-256 PKCS#8 private key"
    }
    val algorithm = readDerChildren(fields[1].content)
    require(algorithm.size == 2 && algorithm[0].tag == 0x06 && algorithm[1].tag == 0x06)
    require(algorithm[0].content.contentEquals(EC_PUBLIC_KEY_OID) && algorithm[1].content.contentEquals(P256_OID)) {
        "Unsupported EC private-key algorithm"
    }
    val privateFields = readDerChildren(readDerRoot(fields[2].content, expectedTag = 0x30).content)
    require(privateFields.size >= 2 && privateFields[1].tag == 0x04) { "Invalid P-256 ECPrivateKey" }
    val scalar = privateFields[1].content
    require(scalar.size == 32) { "Invalid P-256 private scalar" }
    val publicField = privateFields.firstOrNull { it.tag == 0xa1 } ?: error("P-256 private key is missing its public point")
    val bitString = readDerRoot(publicField.content, expectedTag = 0x03).content
    require(bitString.size == 66 && bitString[0] == 0.toByte()) { "Invalid P-256 public point" }
    val point = bitString.copyOfRange(1, bitString.size)
    require(point[0] == 0x04.toByte()) { "P-256 public point must be uncompressed" }
    return scalar to point
}

private data class DerElement(
    val tag: Int,
    val content: ByteArray,
    val endOffset: Int,
)

private fun readDerRoot(
    encoded: ByteArray,
    expectedTag: Int,
): DerElement {
    val element = readDerElement(encoded, 0)
    require(element.tag == expectedTag && element.endOffset == encoded.size) { "Invalid DER encoding" }
    return element
}

private fun readDerChildren(encoded: ByteArray): List<DerElement> {
    val children = mutableListOf<DerElement>()
    var offset = 0
    while (offset < encoded.size) {
        val child = readDerElement(encoded, offset)
        children += child
        offset = child.endOffset
    }
    require(offset == encoded.size)
    return children
}

private fun readDerElement(
    encoded: ByteArray,
    offset: Int,
): DerElement {
    require(offset >= 0 && offset + 2 <= encoded.size)
    val tag = encoded[offset].toInt() and 0xff
    val firstLength = encoded[offset + 1].toInt() and 0xff
    val headerSize: Int
    val length: Int
    if (firstLength < 0x80) {
        headerSize = 2
        length = firstLength
    } else {
        val lengthBytes = firstLength and 0x7f
        require(lengthBytes in 1..4 && offset + 2 + lengthBytes <= encoded.size)
        var parsed = 0
        for (index in 0 until lengthBytes) parsed = (parsed shl 8) or (encoded[offset + 2 + index].toInt() and 0xff)
        headerSize = 2 + lengthBytes
        length = parsed
    }
    val contentStart = offset + headerSize
    val end = contentStart + length
    require(length >= 0 && end <= encoded.size)
    return DerElement(tag, encoded.copyOfRange(contentStart, end), end)
}

private fun derSequence(content: ByteArray): ByteArray = der(0x30, content)

private fun derOid(oidBody: ByteArray): ByteArray = der(0x06, oidBody)

private fun der(
    tag: Int,
    content: ByteArray,
): ByteArray {
    val length =
        when {
            content.size < 0x80 -> byteArrayOf(content.size.toByte())
            content.size <= 0xff -> byteArrayOf(0x81.toByte(), content.size.toByte())
            else -> byteArrayOf(0x82.toByte(), (content.size ushr 8).toByte(), content.size.toByte())
        }
    return byteArrayOf(tag.toByte()) + length + content
}

private val EC_PUBLIC_KEY_OID = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02, 0x01)
private val P256_OID = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07)
