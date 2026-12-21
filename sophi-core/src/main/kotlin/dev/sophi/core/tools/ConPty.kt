package dev.sophi.core.tools

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.stream.Stream
import kotlin.concurrent.thread

/** Windows' pseudo console (Windows 10 1809+): a real terminal for `terminal_start`, through kernel32 via JNA. */
internal object ConPty {
    /** CreatePseudoConsole exists in this kernel32. Only ask on Windows. */
    val available: Boolean by lazy {
        runCatching { NativeLibrary.getInstance("kernel32").getFunction("CreatePseudoConsole"); true }.getOrDefault(false)
    }

    private val k by lazy { Native.load("kernel32", Kernel32::class.java) }

    private const val SIZE = (40 shl 16) or 120 // COORD{X=120, Y=40}, as `stty cols 120 rows 40` elsewhere
    private const val PROC_THREAD_ATTRIBUTE_PSEUDOCONSOLE = 0x00020016L
    private const val EXTENDED_STARTUPINFO_PRESENT = 0x00080000
    private const val CREATE_UNICODE_ENVIRONMENT = 0x00000400
    private const val STARTF_USESTDHANDLES = 0x00000100
    private val INVALID_HANDLE: Pointer = Pointer.createConstant(-1L)

    /**
     * Starts [builder]'s command, directory and environment on a new pseudo console; everything it prints goes to [log].
     * Throws [IllegalStateException] with the reason when Windows refuses.
     */
    fun start(builder: ProcessBuilder, log: File): Process {
        val inRead = PointerByReference(); val inWrite = PointerByReference()
        val outRead = PointerByReference(); val outWrite = PointerByReference()
        check(k.CreatePipe(inRead, inWrite, null, 0)) { "couldn't open a terminal: CreatePipe error ${Native.getLastError()}" }
        if (!k.CreatePipe(outRead, outWrite, null, 0)) {
            close(inRead.value, inWrite.value); error("couldn't open a terminal: CreatePipe error ${Native.getLastError()}")
        }
        val pc = PointerByReference()
        val hr = k.CreatePseudoConsole(SIZE, inRead.value, outWrite.value, 0, pc)
        if (hr != 0) {
            close(inRead.value, inWrite.value, outRead.value, outWrite.value)
            error("couldn't open a terminal: CreatePseudoConsole error 0x${Integer.toHexString(hr)}")
        }
        val pi = ProcessInformation()
        try {
            val size = Memory(Native.SIZE_T_SIZE.toLong())
            k.InitializeProcThreadAttributeList(null, 1, 0, size)
            val list = Memory(if (Native.SIZE_T_SIZE == 8) size.getLong(0) else size.getInt(0).toLong())
            check(k.InitializeProcThreadAttributeList(list, 1, 0, size)) { "couldn't open a terminal: InitializeProcThreadAttributeList failed" }
            try {
                check(k.UpdateProcThreadAttribute(list, 0, Pointer.createConstant(PROC_THREAD_ATTRIBUTE_PSEUDOCONSOLE), pc.value,
                    Pointer.createConstant(Native.POINTER_SIZE.toLong()), null, null)) { "couldn't open a terminal: UpdateProcThreadAttribute failed" }
                val si = StartupInfoEx().apply {
                    // invalid, not inherited: else a child of a JVM whose own stdio is redirected writes there, not to the console
                    dwFlags = STARTF_USESTDHANDLES
                    hStdInput = INVALID_HANDLE; hStdOutput = INVALID_HANDLE; hStdError = INVALID_HANDLE
                    lpAttributeList = list
                    cb = size()
                }
                val env = builder.environment().entries.sortedBy { it.key.uppercase() }
                    .joinToString("") { "${it.key}=${it.value}\u0000" }.ifEmpty { "\u0000" } + "\u0000"
                val envBlock = Memory(env.length * 2L).apply { write(0, env.toCharArray(), 0, env.length) }
                val cmdLine = (windowsCommandLine(builder.command()) + "\u0000").toCharArray()
                check(k.CreateProcessW(null, cmdLine, null, null, false, EXTENDED_STARTUPINFO_PRESENT or CREATE_UNICODE_ENVIRONMENT,
                    envBlock, builder.directory()?.let { WString(it.absolutePath) }, si, pi)) {
                    "couldn't start ${builder.command().first()}: CreateProcess error ${Native.getLastError()}"
                }
            } finally { k.DeleteProcThreadAttributeList(list) }
        } catch (e: Throwable) {
            k.ClosePseudoConsole(pc.value)
            close(inWrite.value, outRead.value)
            throw e
        } finally {
            // the console holds its own copies of these two now
            close(inRead.value, outWrite.value)
        }
        pi.hThread?.let { k.CloseHandle(it) }
        log.createNewFile()
        return ConPtyProcess(k, pi.hProcess!!, pi.dwProcessId.toLong(), pc.value, inWrite.value, outRead.value, log)
    }

    private fun close(vararg handles: Pointer?) = handles.forEach { h -> h?.let { k.CloseHandle(it) } }
}

private class ConPtyProcess(
    private val k: Kernel32, private val hProcess: Pointer, private val pid: Long,
    pc: Pointer, private val input: Pointer, output: Pointer, log: File,
) : Process() {
    private val pump = thread(isDaemon = true, name = "conpty-$pid-out") {
        FileOutputStream(log, true).use { f ->
            val buf = ByteArray(8192)
            val n = IntByReference()
            while (k.ReadFile(output, buf, buf.size, n, null) && n.value > 0) { f.write(buf, 0, n.value); f.flush() }
        }
        k.CloseHandle(output)
    }

    init {
        // The output pipe only breaks once the console closes: close it when the program ends (that also ends
        // whatever else it left attached), so the pump drains the last frame and stops.
        thread(isDaemon = true, name = "conpty-$pid-exit") {
            k.WaitForSingleObject(hProcess, -1)
            k.ClosePseudoConsole(pc)
            k.CloseHandle(input)
        }
    }

    private val stdin = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            // a console's Enter is \r; \n there is Ctrl-J
            val bytes = String(b, off, len, Charsets.UTF_8).replace("\r\n", "\r").replace('\n', '\r').toByteArray()
            if (!k.WriteFile(input, bytes, bytes.size, IntByReference(), null))
                throw IOException("the terminal stopped reading input (error ${Native.getLastError()})")
        }
    }

    override fun getOutputStream(): OutputStream = stdin
    override fun getInputStream(): InputStream = InputStream.nullInputStream()
    override fun getErrorStream(): InputStream = InputStream.nullInputStream()
    override fun pid() = pid
    override fun toHandle(): ProcessHandle = ProcessHandle.of(pid).orElseThrow { UnsupportedOperationException("process $pid has ended") }
    override fun descendants(): Stream<ProcessHandle> = ProcessHandle.of(pid).map { it.descendants() }.orElse(Stream.empty())

    override fun waitFor(): Int {
        k.WaitForSingleObject(hProcess, -1)
        pump.join()
        return exitValue()
    }

    override fun exitValue(): Int {
        if (k.WaitForSingleObject(hProcess, 0) != 0) throw IllegalThreadStateException("process $pid hasn't exited")
        val code = IntByReference()
        k.GetExitCodeProcess(hProcess, code)
        return code.value
    }

    override fun destroy() { k.TerminateProcess(hProcess, 1) }
}

@Suppress("FunctionName")
internal interface Kernel32 : Library {
    fun CreatePipe(read: PointerByReference, write: PointerByReference, attributes: Pointer?, size: Int): Boolean
    fun CreatePseudoConsole(size: Int, input: Pointer, output: Pointer, flags: Int, pc: PointerByReference): Int
    fun ClosePseudoConsole(pc: Pointer)
    fun InitializeProcThreadAttributeList(list: Pointer?, count: Int, flags: Int, size: Pointer): Boolean
    fun UpdateProcThreadAttribute(list: Pointer, flags: Int, attribute: Pointer, value: Pointer, size: Pointer, previous: Pointer?, returned: Pointer?): Boolean
    fun DeleteProcThreadAttributeList(list: Pointer)
    fun CreateProcessW(app: WString?, cmdLine: CharArray, processAttributes: Pointer?, threadAttributes: Pointer?, inherit: Boolean,
                       flags: Int, env: Pointer?, cwd: WString?, startupInfo: StartupInfoEx, info: ProcessInformation): Boolean
    fun ReadFile(h: Pointer, buf: ByteArray, size: Int, read: IntByReference, overlapped: Pointer?): Boolean
    fun WriteFile(h: Pointer, buf: ByteArray, size: Int, written: IntByReference, overlapped: Pointer?): Boolean
    fun WaitForSingleObject(h: Pointer, ms: Int): Int
    fun GetExitCodeProcess(h: Pointer, code: IntByReference): Boolean
    fun TerminateProcess(h: Pointer, code: Int): Boolean
    fun CloseHandle(h: Pointer): Boolean
}

@Structure.FieldOrder("cb", "lpReserved", "lpDesktop", "lpTitle", "dwX", "dwY", "dwXSize", "dwYSize", "dwXCountChars",
    "dwYCountChars", "dwFillAttribute", "dwFlags", "wShowWindow", "cbReserved2", "lpReserved2", "hStdInput", "hStdOutput",
    "hStdError", "lpAttributeList")
internal class StartupInfoEx : Structure() {
    @JvmField var cb = 0
    @JvmField var lpReserved: Pointer? = null
    @JvmField var lpDesktop: Pointer? = null
    @JvmField var lpTitle: Pointer? = null
    @JvmField var dwX = 0
    @JvmField var dwY = 0
    @JvmField var dwXSize = 0
    @JvmField var dwYSize = 0
    @JvmField var dwXCountChars = 0
    @JvmField var dwYCountChars = 0
    @JvmField var dwFillAttribute = 0
    @JvmField var dwFlags = 0
    @JvmField var wShowWindow: Short = 0
    @JvmField var cbReserved2: Short = 0
    @JvmField var lpReserved2: Pointer? = null
    @JvmField var hStdInput: Pointer? = null
    @JvmField var hStdOutput: Pointer? = null
    @JvmField var hStdError: Pointer? = null
    @JvmField var lpAttributeList: Pointer? = null
}

@Structure.FieldOrder("hProcess", "hThread", "dwProcessId", "dwThreadId")
internal class ProcessInformation : Structure() {
    @JvmField var hProcess: Pointer? = null
    @JvmField var hThread: Pointer? = null
    @JvmField var dwProcessId = 0
    @JvmField var dwThreadId = 0
}
