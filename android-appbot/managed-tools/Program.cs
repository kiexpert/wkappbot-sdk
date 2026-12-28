namespace WkTools;

/// The tool is chosen by the name the program was started under, else by the first argument: `wktools tree -N .`
/// Every tool is `int Run(string[] args)`. A command or option a tool does not support is named and exits 2.
internal static class Program
{
    private static readonly Dictionary<string, Func<string[], int>> Tools = new()
    {
        ["spike"] = SpikeTool.Run,
        ["tree"] = TreeTool.Run,
        ["dig"] = DigTool.Run,
        ["wget"] = WgetTool.Run,
    };

    private static int Main(string[] args)
    {
        var name = Path.GetFileNameWithoutExtension(Environment.GetCommandLineArgs()[0]);
        if (!Tools.ContainsKey(name))
        {
            if (args.Length == 0) return Unsupported("wktools", "no tool named; tools: " + string.Join(' ', Tools.Keys));
            (name, args) = (args[0], args[1..]);
        }
        return Tools.TryGetValue(name, out var run) ? run(args) : Unsupported(name, "no such tool");
    }

    internal static int Unsupported(string tool, string what)
    {
        Console.Error.WriteLine($"{tool}: not supported: {what}");
        return 2;
    }
}
