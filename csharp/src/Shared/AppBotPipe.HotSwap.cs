// SPDX-License-Identifier: MIT
// AppBotPipe.HotSwap.cs -- Hot-swap staging/promotion entry points for AppBotPipe.
// Linked via csproj: <Compile Include="..\..\Shared\AppBotPipe.HotSwap.cs" Link="Shared\AppBotPipe.HotSwap.cs" />
//
//   AppBotPipe.PromoteNewExeIfPending(exePath) -- rename <exe>.new.exe -> <exe>
//   AppBotPipe.TryRenameSwap(exePath)          -- same, returns whether a swap happened
//   AppBotPipe.FillMissingFromNewExe(exePath)  -- copy <exe>.new.exe -> <exe> when <exe> is missing
//
// Both Launcher and Core need this: Launcher promotes Core before spawn
// (pre-UAC path), Core promotes itself before restart (Eye hot-swap).

using System.IO;

internal static partial class AppBotPipe
{
    /// <summary>
    /// If <paramref name="exePath"/>.new.exe exists and is a complete Windows exe, put it in place of <paramref name="exePath"/>
    /// and keep the old one as <c>.bak</c> (File.Replace; if that fails the old exe is moved aside and moved back on any error,
    /// so a failed swap never leaves the folder without an exe). A missing, still-being-written or corrupt .new.exe is left alone
    /// (one WARN line for a corrupt one) and the old exe stays.
    /// Returns true if a swap happened (caller should re-resolve the exe path if it cached it); false on any other outcome.
    /// </summary>
    public static bool PromoteNewExeIfPending(string exePath)
    {
        try
        {
            if (string.IsNullOrEmpty(exePath)) return false;
            var dir = Path.GetDirectoryName(exePath) ?? ".";
            var name = Path.GetFileNameWithoutExtension(exePath);
            var ext = Path.GetExtension(exePath);
            var newPath = Path.Combine(dir, name + ".new" + ext);
            if (!File.Exists(newPath)) return false;

            var why = CheckExe(newPath);
            if (why != null)
            {
                if (why != "busy") Console.Error.WriteLine($"[HOT-SWAP] WARN {Path.GetFileName(newPath)} is not a valid exe ({why}) -- no swap, keeping {Path.GetFileName(exePath)}");
                return false;
            }
            if (!File.Exists(exePath)) { File.Move(newPath, exePath); return true; }

            var bak = exePath + ".bak";
            try
            {
                File.Replace(newPath, exePath, bak, ignoreMetadataErrors: true);
                return true;
            }
            catch (IOException)
            {
                // A running exe can be renamed but not overwritten: move it aside, put the new one in, undo on any failure.
                try { if (File.Exists(bak)) File.Delete(bak); } catch { }
                File.Move(exePath, bak);
                try { File.Move(newPath, exePath); return true; }
                catch { try { File.Move(bak, exePath); } catch { } throw; }
            }
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"[HOT-SWAP] WARN swap not done ({ex.GetType().Name}: {ex.Message}) -- keeping the current exe");
            return false;
        }
    }

    /// <summary>
    /// When <paramref name="exePath"/> is missing and <paramref name="exePath"/>.new.exe is a complete exe, copy the staged exe
    /// into place (owner 2026-12-15, from the work PC: with only wkappbot-core.new.exe on disk the eye did not come up --
    /// "fill it, even by a copy"). A copy, not a move: a launcher or Eye may be running the .new.exe right now.
    /// Returns true when <paramref name="exePath"/> exists afterwards.
    /// </summary>
    public static bool FillMissingFromNewExe(string exePath)
    {
        try
        {
            if (string.IsNullOrEmpty(exePath)) return false;
            if (File.Exists(exePath)) return true;
            var dir = Path.GetDirectoryName(exePath) ?? ".";
            var newPath = Path.Combine(dir, Path.GetFileNameWithoutExtension(exePath) + ".new" + Path.GetExtension(exePath));
            if (!File.Exists(newPath) || CheckExe(newPath) != null) return false;
            var tmp = exePath + ".fill-" + System.Environment.ProcessId + ".tmp";
            File.Copy(newPath, tmp, overwrite: true);
            try { File.Move(tmp, exePath); } catch { try { File.Delete(tmp); } catch { } }   // another process may have filled it first
            return File.Exists(exePath);
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"[HOT-SWAP] WARN could not fill {Path.GetFileName(exePath)} from the staged exe ({ex.GetType().Name}: {ex.Message})");
            return File.Exists(exePath);
        }
    }

    /// <summary>null = looks like a complete PE exe; "busy" = a writer still has it open; otherwise the reason it is rejected.</summary>
    internal static string? CheckExe(string path)
    {
        try
        {
            using var f = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
            if (f.Length < 64 * 1024) return $"only {f.Length} bytes";
            var head = new byte[64];
            if (f.Read(head, 0, 64) < 64 || head[0] != (byte)'M' || head[1] != (byte)'Z') return "no MZ header";
            var pe = BitConverter.ToInt32(head, 0x3C);
            if (pe < 64 || pe > f.Length - 4) return "bad PE offset";
            f.Position = pe;
            var sig = new byte[4];
            if (f.Read(sig, 0, 4) < 4 || sig[0] != (byte)'P' || sig[1] != (byte)'E' || sig[2] != 0 || sig[3] != 0) return "no PE signature";
            return null;
        }
        catch (IOException) { return "busy"; } // writer (installer/copy) still has it open
        catch (UnauthorizedAccessException) { return "busy"; }
    }

    /// <summary>
    /// Alias for <see cref="PromoteNewExeIfPending(string)"/>. Preserved for callers
    /// that historically used this name (e.g. hack workers).
    /// </summary>
    public static bool TryRenameSwap(string exePath) => PromoteNewExeIfPending(exePath);
}
