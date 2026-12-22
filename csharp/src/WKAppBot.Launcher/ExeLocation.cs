using System.Runtime.InteropServices;

namespace WKAppBot.Launcher;

/// <summary>
/// Where the launcher really lives. Started through a symlink, Environment.ProcessPath can name the link, so
/// wkappbot-core.exe and its data must be looked up beside the final target. Busybox names are NOT taken from here:
/// they keep following the name the process was called with (argv0).
/// </summary>
internal static class ExeLocation
{
    static string? _path;

    public static string? Path => _path ??= Resolve(Environment.ProcessPath);

    /// <summary>Marker the npm installer leaves beside an installed copy.</summary>
    public static bool IsInstalledCopy =>
        File.Exists(System.IO.Path.Combine(System.IO.Path.GetDirectoryName(Path ?? "") ?? ".", ".wkappbot-code-install"));

    static string? Resolve(string? processPath)
    {
        if (string.IsNullOrEmpty(processPath)) return processPath;
        try
        {
            var target = File.ResolveLinkTarget(processPath, returnFinalTarget: true)?.FullName ?? processPath;
            return HasCoreBeside(target) ? target : InstalledHardLinkName(target) ?? target;
        }
        catch { return processPath; } // not resolvable (permissions, odd volume): keep the path we were started with
    }

    static bool HasCoreBeside(string exe) =>
        File.Exists(System.IO.Path.Combine(System.IO.Path.GetDirectoryName(exe) ?? ".", "wkappbot-core.exe"));

    /// <summary>
    /// A hard link has no "target": ask NTFS for the file's other names and take the one that sits beside the core.
    /// Only reached when the core is not beside the path we were started by. Prefers an installed (marked) folder.
    /// </summary>
    static string? InstalledHardLinkName(string exe)
    {
        var root = System.IO.Path.GetPathRoot(System.IO.Path.GetFullPath(exe));
        if (string.IsNullOrEmpty(root)) return null;
        var buffer = new char[32768];
        uint length = (uint)buffer.Length;
        var find = FindFirstFileNameW(exe, 0, ref length, buffer);
        if (find == new IntPtr(-1)) return null;
        string? found = null;
        try
        {
            do
            {
                var name = System.IO.Path.Combine(root, new string(buffer, 0, (int)length).TrimEnd('\0').TrimStart('\\'));
                if (HasCoreBeside(name))
                {
                    if (File.Exists(System.IO.Path.Combine(System.IO.Path.GetDirectoryName(name)!, ".wkappbot-code-install"))) return name;
                    found ??= name;
                }
                length = (uint)buffer.Length;
            } while (FindNextFileNameW(find, ref length, buffer));
        }
        finally { FindClose(find); }
        return found;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern IntPtr FindFirstFileNameW(string fileName, uint flags, ref uint length, [Out] char[] linkName);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    static extern bool FindNextFileNameW(IntPtr find, ref uint length, [Out] char[] linkName);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    static extern bool FindClose(IntPtr find);
}
