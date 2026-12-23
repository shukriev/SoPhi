package dev.sophi.core.credentials

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference

/**
 * The Windows Credential Manager through advapi32 (JNA, no process, no argument): a generic credential per secret,
 * target `service/account`, the value a UTF-8 blob in the user's store. Every value read or written joins [mask].
 */
class WindowsCredentialStore(
    private val service: String = "dev.sophi.credentials",
    private val mask: SecretMask? = null,
) : CredentialStore {
    override fun get(name: String, actor: String): String? {
        val out = PointerByReference()
        if (!api.CredReadW(WString(target(name, actor)), CRED_TYPE_GENERIC, 0, out)) return null
        val raw = out.value
        try {
            val cred = CredentialW(raw).also { it.read() }
            val blob = cred.CredentialBlob?.getByteArray(0, cred.CredentialBlobSize) ?: return null
            return String(blob, Charsets.UTF_8).takeIf { it.isNotEmpty() }?.also { mask?.add(it) }
        } finally { api.CredFree(raw) }
    }

    override fun set(name: String, value: String, actor: String) {
        val acct = account(name, actor)
        require(acct.none { it.isISOControl() }) { "A secret's name can't contain control characters." }
        val bytes = value.toByteArray(Charsets.UTF_8)
        // ponytail: Credential Manager refuses a blob over 2560 bytes (CRED_MAX_CREDENTIAL_BLOB_SIZE); the check below reports it.
        val blob = Memory(maxOf(bytes.size, 1).toLong()).apply { write(0, bytes, 0, bytes.size) }
        val targetName = wide("$service/$acct")
        val cred = CredentialW().apply {
            Type = CRED_TYPE_GENERIC
            TargetName = targetName
            CredentialBlobSize = bytes.size
            CredentialBlob = blob
            Persist = CRED_PERSIST_LOCAL_MACHINE
        }
        check(api.CredWriteW(cred, 0)) { "Couldn't save it in the Credential Manager: error ${Native.getLastError()}" }
        mask?.add(value)
    }

    override fun remove(name: String, actor: String) {
        api.CredDeleteW(WString(target(name, actor)), CRED_TYPE_GENERIC, 0)
    }

    override fun names(actor: String): List<String> {
        val count = IntByReference(); val out = PointerByReference()
        if (!api.CredEnumerateW(WString("$service/*"), 0, count, out)) return emptyList()
        val raw = out.value
        try {
            val prefix = if (actor == LOCAL_ACTOR) "" else "$actor/"
            return raw.getPointerArray(0, count.value).mapNotNull { p ->
                CredentialW(p).also { it.read() }.TargetName?.getWideString(0)?.removePrefix("$service/")
            }.filter { if (prefix.isEmpty()) '/' !in it else it.startsWith(prefix) }.map { it.removePrefix(prefix) }.sorted()
        } finally { api.CredFree(raw) }
    }

    private fun target(name: String, actor: String) = "$service/${account(name, actor)}"

    private fun wide(s: String): Memory {
        val chars = (s + "\u0000").toCharArray()
        return Memory(chars.size * 2L).apply { write(0, chars, 0, chars.size) }
    }

    private companion object {
        const val CRED_TYPE_GENERIC = 1
        const val CRED_PERSIST_LOCAL_MACHINE = 2
        val api by lazy { Native.load("advapi32", Advapi32::class.java) }
    }
}

@Suppress("FunctionName")
internal interface Advapi32 : Library {
    fun CredWriteW(credential: CredentialW, flags: Int): Boolean
    fun CredReadW(target: WString, type: Int, flags: Int, credential: PointerByReference): Boolean
    fun CredDeleteW(target: WString, type: Int, flags: Int): Boolean
    fun CredEnumerateW(filter: WString, flags: Int, count: IntByReference, credentials: PointerByReference): Boolean
    fun CredFree(buffer: Pointer)
}

/** CREDENTIALW; FILETIME is two DWORDs. JNA pads for 64-bit the way the C compiler does. */
@Structure.FieldOrder("Flags", "Type", "TargetName", "Comment", "LastWrittenLow", "LastWrittenHigh", "CredentialBlobSize",
    "CredentialBlob", "Persist", "AttributeCount", "Attributes", "TargetAlias", "UserName")
internal class CredentialW() : Structure() {
    constructor(p: Pointer) : this() { useMemory(p) }

    @JvmField var Flags = 0
    @JvmField var Type = 0
    @JvmField var TargetName: Pointer? = null
    @JvmField var Comment: Pointer? = null
    @JvmField var LastWrittenLow = 0
    @JvmField var LastWrittenHigh = 0
    @JvmField var CredentialBlobSize = 0
    @JvmField var CredentialBlob: Pointer? = null
    @JvmField var Persist = 0
    @JvmField var AttributeCount = 0
    @JvmField var Attributes: Pointer? = null
    @JvmField var TargetAlias: Pointer? = null
    @JvmField var UserName: Pointer? = null
}
