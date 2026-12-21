package dev.sophi.core.tools

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Where [WindowsSandbox.environment] hands the helper the command line and the temp folder. */
const val SANDBOX_COMMAND_ENV = "SOPHI_SANDBOX_COMMAND"
const val SANDBOX_TEMP_ENV = "SOPHI_SANDBOX_TEMP"
/** Where the helper keeps its compiled DLL; absent = compile in memory every command. */
const val SANDBOX_HELPER_ENV = "SOPHI_SANDBOX_HELPER"

/** [argv] as one Windows command line, quoted so CommandLineToArgvW (and the C runtime) split it back the same. */
fun windowsCommandLine(argv: List<String>): String = argv.joinToString(" ") { arg ->
    if (arg.isNotEmpty() && arg.none { it == ' ' || it == '\t' || it == '"' }) return@joinToString arg
    buildString {
        append('"')
        var slashes = 0
        for (c in arg) {
            when (c) {
                '\\' -> slashes++
                '"' -> { append("\\".repeat(slashes * 2 + 1)).append('"'); slashes = 0 }
                else -> { append("\\".repeat(slashes)).append(c); slashes = 0 }
            }
        }
        append("\\".repeat(slashes * 2)).append('"')
    }
}

/**
 * Starts the command line with this process's token restricted (no privileges) and lowered to Low
 * integrity, in a Job object that kills the whole tree when this helper exits (a timeout kill).
 * Windows PowerShell compiles it with Add-Type (once, to [defaultHelperDll]), so nothing is downloaded, shipped or signed.
 */
private val HELPER_CS = """
using System;
using System.Text;
using System.Runtime.InteropServices;
public static class SophiLowBox {
  [StructLayout(LayoutKind.Sequential)] struct SID_AND_ATTRIBUTES { public IntPtr Sid; public uint Attributes; }
  [StructLayout(LayoutKind.Sequential)] struct TOKEN_MANDATORY_LABEL { public SID_AND_ATTRIBUTES Label; }
  [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)] struct STARTUPINFO {
    public int cb; public string lpReserved; public string lpDesktop; public string lpTitle;
    public int dwX; public int dwY; public int dwXSize; public int dwYSize; public int dwXCountChars; public int dwYCountChars;
    public int dwFillAttribute; public int dwFlags; public short wShowWindow; public short cbReserved2;
    public IntPtr lpReserved2; public IntPtr hStdInput; public IntPtr hStdOutput; public IntPtr hStdError; }
  [StructLayout(LayoutKind.Sequential)] struct PROCESS_INFORMATION { public IntPtr hProcess; public IntPtr hThread; public int dwProcessId; public int dwThreadId; }
  [StructLayout(LayoutKind.Sequential)] struct BASIC_LIMIT { public long PerProcessUserTimeLimit; public long PerJobUserTimeLimit; public uint LimitFlags;
    public UIntPtr MinimumWorkingSetSize; public UIntPtr MaximumWorkingSetSize; public uint ActiveProcessLimit; public UIntPtr Affinity;
    public uint PriorityClass; public uint SchedulingClass; }
  [StructLayout(LayoutKind.Sequential)] struct IO_COUNTERS { public ulong R; public ulong W; public ulong O; public ulong RB; public ulong WB; public ulong OB; }
  [StructLayout(LayoutKind.Sequential)] struct EXTENDED_LIMIT { public BASIC_LIMIT Basic; public IO_COUNTERS Io;
    public UIntPtr ProcessMemoryLimit; public UIntPtr JobMemoryLimit; public UIntPtr PeakProcessMemoryUsed; public UIntPtr PeakJobMemoryUsed; }

  [DllImport("kernel32.dll")] static extern IntPtr GetCurrentProcess();
  [DllImport("kernel32.dll")] static extern IntPtr GetStdHandle(int n);
  [DllImport("advapi32.dll", SetLastError = true)] static extern bool OpenProcessToken(IntPtr p, uint access, out IntPtr t);
  [DllImport("advapi32.dll", SetLastError = true)] static extern bool CreateRestrictedToken(IntPtr t, uint flags, uint nDisable, IntPtr disable,
    uint nDelete, IntPtr delete, uint nRestrict, IntPtr restrict, out IntPtr nt);
  [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool ConvertStringSidToSid(string s, out IntPtr sid);
  [DllImport("advapi32.dll")] static extern int GetLengthSid(IntPtr sid);
  [DllImport("advapi32.dll", SetLastError = true)] static extern bool SetTokenInformation(IntPtr t, int cls, ref TOKEN_MANDATORY_LABEL tml, int len);
  [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool CreateProcessAsUser(IntPtr t, string app, StringBuilder cmd,
    IntPtr pa, IntPtr ta, bool inherit, uint flags, IntPtr env, string dir, ref STARTUPINFO si, out PROCESS_INFORMATION pi);
  [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern IntPtr CreateJobObject(IntPtr a, string name);
  [DllImport("kernel32.dll", SetLastError = true)] static extern bool SetInformationJobObject(IntPtr job, int cls, ref EXTENDED_LIMIT info, int len);
  [DllImport("kernel32.dll", SetLastError = true)] static extern bool AssignProcessToJobObject(IntPtr job, IntPtr p);
  [DllImport("kernel32.dll")] static extern bool TerminateProcess(IntPtr p, uint code);
  [DllImport("kernel32.dll")] static extern uint ResumeThread(IntPtr t);
  [DllImport("kernel32.dll")] static extern uint WaitForSingleObject(IntPtr h, uint ms);
  [DllImport("kernel32.dll")] static extern bool GetExitCodeProcess(IntPtr p, out uint code);

  static void Check(bool ok, string what) { if (!ok) throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error(), what); }

  public static int Run(string commandLine) {
    IntPtr token; IntPtr low; IntPtr sid;
    Check(OpenProcessToken(GetCurrentProcess(), 0x02000000, out token), "OpenProcessToken");
    Check(CreateRestrictedToken(token, 0x1, 0, IntPtr.Zero, 0, IntPtr.Zero, 0, IntPtr.Zero, out low), "CreateRestrictedToken");
    Check(ConvertStringSidToSid("S-1-16-4096", out sid), "ConvertStringSidToSid");
    TOKEN_MANDATORY_LABEL label = new TOKEN_MANDATORY_LABEL();
    label.Label.Sid = sid; label.Label.Attributes = 0x20;
    Check(SetTokenInformation(low, 25, ref label, Marshal.SizeOf(label) + GetLengthSid(sid)), "SetTokenInformation");
    IntPtr job = CreateJobObject(IntPtr.Zero, null);
    Check(job != IntPtr.Zero, "CreateJobObject");
    EXTENDED_LIMIT limit = new EXTENDED_LIMIT();
    limit.Basic.LimitFlags = 0x2000;
    Check(SetInformationJobObject(job, 9, ref limit, Marshal.SizeOf(limit)), "SetInformationJobObject");
    STARTUPINFO si = new STARTUPINFO();
    si.cb = Marshal.SizeOf(si); si.dwFlags = 0x100;
    si.hStdInput = GetStdHandle(-10); si.hStdOutput = GetStdHandle(-11); si.hStdError = GetStdHandle(-12);
    PROCESS_INFORMATION pi;
    Check(CreateProcessAsUser(low, null, new StringBuilder(commandLine), IntPtr.Zero, IntPtr.Zero, true, 0x4, IntPtr.Zero, null, ref si, out pi), "CreateProcessAsUser");
    if (!AssignProcessToJobObject(job, pi.hProcess)) { TerminateProcess(pi.hProcess, 1); Check(false, "AssignProcessToJobObject"); }
    ResumeThread(pi.hThread);
    WaitForSingleObject(pi.hProcess, 0xFFFFFFFF);
    uint code;
    GetExitCodeProcess(pi.hProcess, out code);
    return (int)code;
  }
}
""".trimIndent()

/** The helper's DLL in SoPhi's cache, named by a hash of [HELPER_CS] so a changed helper compiles afresh. */
fun defaultHelperDll(): Path {
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(HELPER_CS.toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }
    return Path.of(System.getProperty("user.home"), ".sophi", "cache", "sandbox-helper-$hash.dll")
}

/** Which SoPhi process ([pid]) gave which folder a Low label: one `pid<TAB>path` line in [defaultLabelRecord]. */
data class LabelRecord(val pid: Long, val path: String)

/** Under the SoPhi home, so a session that crashed with a labelled workspace gets it unlabelled at the next start. */
fun defaultLabelRecord(): Path = Path.of(System.getProperty("user.home"), ".sophi", "sandbox-labels.txt")

/** Folders to take the Low label off: on Windows, those whose SoPhi has gone and that no running SoPhi still uses. */
fun staleLabels(os: HostOs, records: List<LabelRecord>, alive: (Long) -> Boolean): List<String> {
    if (os != HostOs.WINDOWS) return emptyList()
    val inUse = records.filter { alive(it.pid) }.map { it.path }
    return records.filter { r -> !alive(r.pid) && inUse.none { it.equals(r.path, ignoreCase = true) } }.map { it.path }.distinct()
}

/**
 * Resets [path] and everything in it to Medium, the level a file without a label has: files a sandboxed command
 * made carry their own Low label, so the whole tree is walked. icacls can't delete a label, only set one.
 */
fun unlabelCommand(path: String): List<String> = listOf("icacls", path, "/setintegritylevel", "(OI)(CI)M", "/T", "/C", "/Q")

// ponytail: pid reuse can make a crashed session's pid look alive; its label then waits for a later start
private fun processAlive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

/** Runs [cmd]; null when it worked, otherwise its output. */
private fun runQuietly(cmd: List<String>): String? = runCatching {
    val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
    p.outputStream.close()
    val text = p.inputStream.bufferedReader().readText()
    if (p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0) null else text.trim()
}.getOrElse { it.message ?: it.toString() }

/** One process at a time, one thread at a time (a JVM can't hold two locks on one file): [change] the record. */
private val recordLock = Any()
private fun <T> updateRecord(record: Path, change: (List<LabelRecord>) -> Pair<List<LabelRecord>, T>): T = synchronized(recordLock) {
    Files.createDirectories(record.parent)
    FileChannel.open(record, CREATE, READ, WRITE).use { ch ->
        ch.lock()
        val bytes = ByteBuffer.allocate(ch.size().toInt()).also { while (it.hasRemaining() && ch.read(it) >= 0) {} }.array()
        val records = String(bytes).lines().mapNotNull { line ->
            line.split('\t', limit = 2).takeIf { it.size == 2 }?.let { (pid, path) -> pid.toLongOrNull()?.let { LabelRecord(it, path) } }
        }
        val (next, result) = change(records)
        ch.truncate(0)
        ch.write(ByteBuffer.wrap(next.joinToString("") { "${it.pid}\t${it.path}\n" }.toByteArray()), 0)
        result
    }
}

private val HELPER_SCRIPT = "\$ErrorActionPreference = 'Stop'\n" +
    "\$src = @'\n$HELPER_CS\n'@\n" +
    // read, then removed, so the command doesn't inherit them
    "\$cl = \$env:$SANDBOX_COMMAND_ENV; \$dll = \$env:$SANDBOX_HELPER_ENV; \$env:TEMP = \$env:$SANDBOX_TEMP_ENV; \$env:TMP = \$env:TEMP\n" +
    "Remove-Item Env:$SANDBOX_COMMAND_ENV, Env:$SANDBOX_HELPER_ENV, Env:$SANDBOX_TEMP_ENV -ErrorAction SilentlyContinue\n" +
    // compiled to a side file and renamed into place, so a racing command never loads half a DLL; any failure
    // falls back to compiling in memory
    "if (\$dll) { try {\n" +
    "  if (-not (Test-Path -LiteralPath \$dll)) {\n" +
    "    New-Item -ItemType Directory -Force -Path (Split-Path -Parent \$dll) | Out-Null\n" +
    "    \$tmp = \"\$dll.\$PID.tmp.dll\"\n" +
    "    Add-Type -TypeDefinition \$src -OutputAssembly \$tmp -OutputType Library\n" +
    "    try { Move-Item -LiteralPath \$tmp -Destination \$dll } catch { Remove-Item -LiteralPath \$tmp -ErrorAction SilentlyContinue }\n" +
    "  }\n" +
    "  if (-not ('SophiLowBox' -as [type])) { Add-Type -Path \$dll }\n" +
    "} catch {} }\n" +
    "if (-not ('SophiLowBox' -as [type])) { Add-Type -TypeDefinition \$src }\n" +
    "if (-not \$cl -or -not \$env:TEMP) { [Console]::Error.WriteLine('sandbox: no command given'); exit 1 }\n" +
    "try { exit [SophiLowBox]::Run(\$cl) } catch { [Console]::Error.WriteLine('sandbox: ' + \$_.Exception.Message); exit 1 }\n"

private val HELPER_ARGV = listOf("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
    "-EncodedCommand", Base64.getEncoder().encodeToString(HELPER_SCRIPT.toByteArray(Charsets.UTF_16LE)))

/**
 * Windows' sandbox around each command: a restricted, Low-integrity token in a kill-on-close Job
 * object. Low integrity is Windows' "no write up": the command reads what the user can, but writes
 * only where [labelCommands] put a Low label (the workspace and [lowTemp], which TEMP/TMP point at).
 * Run through Windows PowerShell, which every Windows has, so SoPhi needs no native library.
 *
 * Can't: turn the network off (needs AppContainer or firewall rules), or write package-manager caches
 * under %LOCALAPPDATA%. The workspace's label is written down in [record] and taken off at [release]
 * (session end) or, after a crash, by [sweep] at the next start. [lowTemp] keeps its label: it is SoPhi's own.
 *
 * [helperDll]: where the compiled helper is cached. It runs at the user's own integrity, so it is never
 * used from a place sandboxed commands can write (the workspace, [lowTemp]): one could swap it.
 */
class WindowsSandbox(
    private val root: Path,
    private val lowTemp: Path = Path.of(System.getProperty("java.io.tmpdir"), "sophi-low"),
    helperDll: Path? = defaultHelperDll(),
    private val record: Path? = defaultLabelRecord(),
    private val pid: Long = ProcessHandle.current().pid(),
    private val alive: (Long) -> Boolean = ::processAlive,
    private val run: (List<String>) -> String? = ::runQuietly,
) {
    @Volatile private var labelled = false

    private val helperDll: Path? = helperDll?.toAbsolutePath()?.normalize()?.takeUnless { dll ->
        listOf(root, lowTemp).any { dll.startsWith(it.toAbsolutePath().normalize()) }
    }

    /**
     * The low-integrity helper, the same for every command: the command line comes from [environment], because
     * inside -EncodedCommand it grows about 3.5 times and a few KB of command would pass Windows' 32,767-character limit.
     */
    fun wrap(command: List<String>): List<String> = HELPER_ARGV

    /** What the process running [wrap] needs in its environment: the command line and where TEMP/TMP point. */
    fun environment(command: List<String>): Map<String, String> = buildMap {
        put(SANDBOX_COMMAND_ENV, windowsCommandLine(command))
        put(SANDBOX_TEMP_ENV, lowTemp.toString())
        helperDll?.let { put(SANDBOX_HELPER_ENV, it.toString()) }
    }

    /** What gives the workspace and [lowTemp] a Low label, inherited by everything in them. */
    fun labelCommands(): List<List<String>> =
        listOf(root, lowTemp).map { listOf("icacls", it.toString(), "/setintegritylevel", "(OI)(CI)L") }

    /** Labels the places commands may write; null when done, otherwise why not. */
    fun prepare(): String? {
        runCatching { Files.createDirectories(lowTemp) }.onFailure { return "couldn't make $lowTemp: ${it.message}" }
        // written down first, so a crash while labelling still gets cleaned up
        record?.let { r ->
            runCatching { updateRecord(r) { (it + LabelRecord(pid, root.toString())).distinct() to Unit } }
                .onFailure { return "couldn't write down the workspace label in $r: ${it.message}" }
        }
        labelled = true
        for (cmd in labelCommands()) {
            run(cmd)?.let { return "couldn't let sandboxed commands write to ${cmd[1]}: $it" }
        }
        return null
    }

    /** Takes the workspace's Low label off unless another running SoPhi uses it; null when done, otherwise why not. */
    fun release(): String? {
        val r = record
        if (!labelled || r == null) return null
        labelled = false
        val path = root.toString()
        return runCatching {
            updateRecord(r) { records ->
                val rest = records.filterNot { it == LabelRecord(pid, path) }
                val shared = rest.any { alive(it.pid) && it.path.equals(path, ignoreCase = true) }
                rest to if (shared) null else run(unlabelCommand(path))
            }
        }.getOrElse { it.message }?.let { "couldn't take the sandbox label off $path: $it" }
    }

    /** Takes off the labels crashed sessions left ([staleLabels]); a folder whose unlabel failed stays for the next start, unless it's gone. */
    fun sweep(os: HostOs = HostOs.current) {
        val r = record ?: return
        if (os != HostOs.WINDOWS || !Files.exists(r)) return
        runCatching {
            updateRecord(r) { records ->
                val failed = staleLabels(os, records, alive).filter { p -> run(unlabelCommand(p)) != null && Files.exists(Path.of(p)) }
                records.filter { alive(it.pid) || it.path in failed } to Unit
            }
        }
    }
}
