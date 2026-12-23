using System;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;

public class SlowPC {
    [StructLayout(LayoutKind.Sequential)]
    private struct STARTUPINFO {
        public uint cb;
        public IntPtr lpReserved;
        public IntPtr lpDesktop;
        public IntPtr lpTitle;
        public uint dwX;
        public uint dwY;
        public uint dwXSize;
        public uint dwYSize;
        public uint dwXCountChars;
        public uint dwYCountChars;
        public uint dwFillAttribute;
        public uint dwFlags;
        public ushort wShowWindow;
        public ushort cbReserved2;
        public IntPtr lpReserved2;
        public IntPtr hStdInput;
        public IntPtr hStdOutput;
        public IntPtr hStdError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_INFORMATION {
        public IntPtr hProcess;
        public IntPtr hThread;
        public uint dwProcessId;
        public uint dwThreadId;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct JOBOBJECT_EXTENDED_LIMIT_INFORMATION {
        public JOBOBJECT_BASIC_LIMIT_INFORMATION BasicLimitInformation;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 6)]
        public ulong[] IoInfo;
        public IntPtr ProcessMemoryLimit;
        public IntPtr JobMemoryLimit;
        public IntPtr PeakProcessMemoryUsed;
        public IntPtr PeakJobMemoryUsed;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct JOBOBJECT_BASIC_LIMIT_INFORMATION {
        public long PerProcessUserTimeLimit;
        public long PerJobUserTimeLimit;
        public uint LimitFlags;
        public IntPtr MinimumWorkingSetSize;
        public IntPtr MaximumWorkingSetSize;
        public uint ActiveProcessLimit;
        public IntPtr Affinity;
        public uint PriorityClass;
        public uint SchedulingClass;
    }

    private const uint DEBUG_ONLY_THIS_PROCESS = 0x2;
    private const uint CREATE_SUSPENDED = 0x4;
    private const uint CREATE_UNICODE_ENVIRONMENT = 0x400;
    private const uint JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000;
    private const uint JOB_OBJECT_LIMIT_BREAKAWAY_OK = 0x800;
    private const uint JOB_OBJECT_LIMIT_SILENT_BREAKAWAY_OK = 0x1000;

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr GetCommandLineW();

    [DllImport("kernel32.dll")]
    private static extern void GetStartupInfoW(ref STARTUPINFO lpStartupInfo);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CreateProcessW(
        string lpApplicationName,
        StringBuilder lpCommandLine,
        IntPtr lpProcessAttributes,
        IntPtr lpThreadAttributes,
        bool bInheritHandles,
        uint dwCreationFlags,
        IntPtr lpEnvironment,
        string lpCurrentDirectory,
        ref STARTUPINFO lpStartupInfo,
        out PROCESS_INFORMATION lpProcessInformation);

    [DllImport("kernel32.dll")]
    private static extern bool DebugActiveProcessStop(uint dwProcessId);

    [DllImport("kernel32.dll")]
    private static extern bool DebugSetProcessKillOnExit(bool KillOnExit);

    [DllImport("kernel32.dll")]
    private static extern IntPtr CreateJobObjectW(IntPtr lpJobAttributes, IntPtr lpName);

    [DllImport("kernel32.dll")]
    private static extern bool SetConsoleCtrlHandler(IntPtr handler, bool add);

    [DllImport("kernel32.dll")]
    private static extern bool SetInformationJobObject(
        IntPtr hJob,
        int JobObjectInfoClass,
        IntPtr lpJobObjectInfo,
        uint cbJobObjectInfoLength);

    [DllImport("kernel32.dll")]
    private static extern bool AssignProcessToJobObject(IntPtr hJob, IntPtr hProcess);

    [DllImport("kernel32.dll")]
    private static extern bool CloseHandle(IntPtr hObject);

    [DllImport("kernel32.dll")]
    private static extern uint WaitForSingleObject(IntPtr hHandle, uint dwMilliseconds);

    [DllImport("kernel32.dll")]
    private static extern bool GetExitCodeProcess(IntPtr hProcess, out uint lpExitCode);

    [DllImport("kernel32.dll")]
    private static extern uint ResumeThread(IntPtr hThread);

    private static void Main() {
        try {
            string cmdLine = Marshal.PtrToStringUni(GetCommandLineW());
            if (cmdLine == null) {
                Environment.Exit(127);
                return;
            }

            int endOfOwn = FindEndOfOwnToken(cmdLine);
            if (endOfOwn >= cmdLine.Length) {
                Environment.Exit(127);
                return;
            }

            string restOfLine = cmdLine.Substring(endOfOwn);
            while (restOfLine.Length > 0 && restOfLine[0] == ' ') {
                restOfLine = restOfLine.Substring(1);
            }

            if (string.IsNullOrEmpty(restOfLine)) {
                Environment.Exit(127);
                return;
            }

            uint times = 1;
            if (restOfLine.Length > 2 && restOfLine[0] == 'x' && char.IsDigit(restOfLine[1]) && restOfLine[2] == ' ') {
                times = (uint)(restOfLine[1] - '0');
                restOfLine = restOfLine.Substring(3).TrimStart(' ');
            }

            uint delayMs = 0;
            string mode = "every";
            ReadConfigFiles(out delayMs, out mode);

            string programName = ExtractProgramName(restOfLine);
            uint delayToUse = GetDelayForProgram(programName, mode, delayMs) * times;

            if (delayToUse > 0) {
                System.Threading.Thread.Sleep((int)delayToUse);
            }

            STARTUPINFO si = new STARTUPINFO();
            si.cb = (uint)Marshal.SizeOf(si);
            GetStartupInfoW(ref si);

            PROCESS_INFORMATION pi;
            uint flags = DEBUG_ONLY_THIS_PROCESS | CREATE_SUSPENDED | CREATE_UNICODE_ENVIRONMENT;

            uint startTime = unchecked((uint)Environment.TickCount);

            bool success = CreateProcessW(
                null,
                new StringBuilder(restOfLine, Math.Max(32768, restOfLine.Length + 1)),
                IntPtr.Zero,
                IntPtr.Zero,
                true,
                flags,
                IntPtr.Zero,
                null,
                ref si,
                out pi);

            if (!success) {
                int err = Marshal.GetLastWin32Error();
                Console.Error.WriteLine("Error: {0}", err);
                Environment.Exit(127);
                return;
            }

            DebugSetProcessKillOnExit(false);
            DebugActiveProcessStop(pi.dwProcessId);

            IntPtr hJob = CreateJobObjectW(IntPtr.Zero, IntPtr.Zero);
            if (hJob != IntPtr.Zero) {
                JOBOBJECT_EXTENDED_LIMIT_INFORMATION jeli = new JOBOBJECT_EXTENDED_LIMIT_INFORMATION();
                jeli.IoInfo = new ulong[6];
                jeli.BasicLimitInformation.LimitFlags =
                    JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE |
                    JOB_OBJECT_LIMIT_BREAKAWAY_OK |
                    JOB_OBJECT_LIMIT_SILENT_BREAKAWAY_OK;

                IntPtr pJeli = Marshal.AllocHGlobal(Marshal.SizeOf(jeli));
                try {
                    Marshal.StructureToPtr(jeli, pJeli, false);
                    SetInformationJobObject(hJob, 9, pJeli, (uint)Marshal.SizeOf(jeli));
                    AssignProcessToJobObject(hJob, pi.hProcess);
                } finally {
                    Marshal.FreeHGlobal(pJeli);
                }
            }

            SetConsoleCtrlHandler(IntPtr.Zero, true);
            if (pi.hThread != IntPtr.Zero) {
                ResumeThread(pi.hThread);
                CloseHandle(pi.hThread);
            }

            WaitForSingleObject(pi.hProcess, 0xFFFFFFFF);
            uint endTime = unchecked((uint)Environment.TickCount);
            uint elapsedMs = unchecked(endTime - startTime) + delayToUse;

            uint exitCode = 0;
            GetExitCodeProcess(pi.hProcess, out exitCode);
            CloseHandle(pi.hProcess);

            if (hJob != IntPtr.Zero) {
                CloseHandle(hJob);
            }

            LogStartup(programName, delayToUse, exitCode, elapsedMs);

            Environment.Exit(unchecked((int)exitCode));
        } catch (Exception ex) {
            Console.Error.WriteLine("Exception: {0}", ex.Message);
            Environment.Exit(127);
        }
    }

    private static int FindEndOfOwnToken(string cmdLine) {
        int i = 0;
        if (i < cmdLine.Length && cmdLine[i] == '"') {
            i++;
            while (i < cmdLine.Length && cmdLine[i] != '"') {
                i++;
            }
            if (i < cmdLine.Length) {
                i++;
            }
        } else {
            while (i < cmdLine.Length && cmdLine[i] != ' ') {
                i++;
            }
        }
        return i;
    }

    private static void ReadConfigFiles(out uint delayMs, out string mode) {
        delayMs = 0;
        mode = "every";

        try {
            string delayFile = @"C:\slowpc\delay.txt";
            if (File.Exists(delayFile)) {
                string text = File.ReadAllText(delayFile).Trim();
                if (!uint.TryParse(text, out delayMs)) {
                    delayMs = 0;
                }
            }
        } catch {
            delayMs = 0;
        }

        try {
            string modeFile = @"C:\slowpc\mode.txt";
            if (File.Exists(modeFile)) {
                string text = File.ReadAllText(modeFile).Trim();
                if (text == "first") {
                    mode = "first";
                }
            }
        } catch {
            mode = "every";
        }
    }

    private static string ExtractProgramName(string cmdLine) {
        int i = 0;
        if (i < cmdLine.Length && cmdLine[i] == '"') {
            i++;
            int start = i;
            while (i < cmdLine.Length && cmdLine[i] != '"') {
                i++;
            }
            return cmdLine.Substring(start, i - start);
        } else {
            int start = i;
            while (i < cmdLine.Length && cmdLine[i] != ' ') {
                i++;
            }
            return cmdLine.Substring(start, i - start);
        }
    }

    private static uint GetDelayForProgram(string programName, string mode, uint delayMs) {
        if (mode != "first") {
            return delayMs;
        }

        string scanCacheDir = @"C:\slowpc\scan";
        try {
            Directory.CreateDirectory(scanCacheDir);
            string cacheFile = Path.Combine(scanCacheDir, Path.GetFileName(programName) + ".cache");
            if (File.Exists(cacheFile)) {
                return delayMs / 10;
            } else {
                File.WriteAllText(cacheFile, "1");
                return delayMs;
            }
        } catch {
            return delayMs;
        }
    }

    private static void LogStartup(string programName, uint delayMs, uint exitCode, uint elapsedMs) {
        try {
            string logFile = @"C:\slowpc\log.txt";
            string logDir = Path.GetDirectoryName(logFile);
            if (!string.IsNullOrEmpty(logDir)) {
                Directory.CreateDirectory(logDir);
            }

            string line = string.Format("{0:yyyy-MM-ddTHH:mm:ss.fffZ} {1} {2} {3} {4}",
                DateTime.UtcNow,
                Path.GetFileName(programName),
                delayMs,
                exitCode,
                elapsedMs);

            for (int retry = 0; retry < 10; retry++) {
                try {
                    using (FileStream fs = new FileStream(
                        logFile,
                        FileMode.Append,
                        FileAccess.Write,
                        FileShare.ReadWrite)) {
                        byte[] data = Encoding.UTF8.GetBytes(line + Environment.NewLine);
                        fs.Write(data, 0, data.Length);
                    }
                    break;
                } catch (IOException) {
                    System.Threading.Thread.Sleep(50);
                }
            }
        } catch {
            // Ignore log write failures
        }
    }
}
