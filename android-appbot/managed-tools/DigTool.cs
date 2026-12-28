using System.Buffers.Binary;
using System.Diagnostics;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace WkTools;

/// dig for WKTools: A, AAAA, CNAME, MX, NS, PTR, SOA, TXT; UDP first, TCP when TC is set.
/// Written from RFC 1035, RFC 3596 and RFC 6891 (EDNS0 OPT, 1232-byte payload size).
/// Exit: 0 answer or NXDOMAIN, 1 other status or usage error, 2 unsupported option, 9 no server or no reply.
internal static class DigTool
{
    private static readonly Dictionary<string, int> Types = new(StringComparer.OrdinalIgnoreCase) { ["A"] = 1, ["NS"] = 2, ["CNAME"] = 5, ["SOA"] = 6, ["PTR"] = 12, ["MX"] = 15, ["TXT"] = 16, ["AAAA"] = 28 };
    private static readonly string[] Rcodes = { "NOERROR", "FORMERR", "SERVFAIL", "NXDOMAIN", "NOTIMP", "REFUSED" };
    private sealed record Question(string Name, int Type);
    private sealed record Rr(string Owner, int Type, uint Ttl, string Data);
    private sealed record Reply(int Flags, int NsCount, int ArCount, List<Rr> Answers);
    private sealed class UsageException(string message) : Exception(message);

    public static int Run(string[] args)
    {
        try { return Execute(args); }
        catch (UsageException e) { Console.Error.WriteLine($"dig: {e.Message}"); return 1; }
    }

    private static int Execute(string[] args)
    {
        string? server = null, typeArg = null, reverse = null, name = null;
        int port = 53, tries = 3, timeoutMs = 5000;
        bool isShort = false;
        for (int i = 0; i < args.Length; i++)
        {
            string a = args[i];
            if (a == "-x") reverse = Value(args, ref i);
            else if (a == "-t") typeArg = Value(args, ref i);
            else if (a == "-p") port = Int(Value(args, ref i), 1, 65535, "port");
            else if (a == "-v") { Console.WriteLine("wktools dig 1.0 (clean room)"); return 0; }
            else if (a == "+short") isShort = true;
            else if (a.StartsWith('@')) server = a[1..];
            else if (a.StartsWith("+time=", StringComparison.Ordinal)) timeoutMs = 1000 * Int(a[6..], 1, 3600, "+time");
            else if (a.StartsWith("+tries=", StringComparison.Ordinal)) tries = Int(a[7..], 1, 100, "+tries");
            else if (a.StartsWith('-') || a.StartsWith('+')) return Program.Unsupported("dig", a);
            else if (typeArg is null && Types.ContainsKey(a)) typeArg = a;
            else if (name is null) name = a;
            else return Program.Unsupported("dig", a);
        }
        if (typeArg is not null && !Types.ContainsKey(typeArg)) return Program.Unsupported("dig", "type " + typeArg);

        // As dig: no name means "." NS; no type means A (PTR for -x).
        var q = reverse is not null ? new Question(ReverseName(reverse), 12)
            : new Question(name is null || name.EndsWith('.') ? name ?? "." : name + ".", Types[typeArg ?? (name is null ? "NS" : "A")]);
        int id = Random.Shared.Next(1, 65536);
        byte[] query = BuildQuery(id, q);
        IPAddress? addr = ServerAddress(server);
        if (addr is null) { Console.Error.WriteLine("dig: no name server (use @server, WK_DNS or /etc/resolv.conf)"); return 9; }

        var ep = new IPEndPoint(addr, port);
        var clock = Stopwatch.StartNew(); string transport = "UDP";
        Reply? reply = null;
        for (int t = 0; t < tries && reply is null; t++) reply = Exchange(ep, SocketType.Dgram, query, id, q, timeoutMs);
        if (reply is not null && (reply.Flags & 0x0200) != 0) // TC: retry the same query over TCP
        {
            transport = "TCP";
            reply = Exchange(ep, SocketType.Stream, query, id, q, timeoutMs);
        }
        if (reply is null) { Console.Error.WriteLine(";; connection timed out; no servers could be reached"); return 9; }

        if (isShort) foreach (var rr in reply.Answers) Console.WriteLine(rr.Data);
        else PrintFull(ep, transport, q, id, reply, clock.ElapsedMilliseconds);
        return (reply.Flags & 0xF) is 0 or 3 ? 0 : 1;
    }

    private static string Value(string[] args, ref int i) =>
        i + 1 < args.Length ? args[++i] : throw new UsageException($"option {args[i]} needs a value");
    private static int Int(string text, int min, int max, string what) =>
        int.TryParse(text, NumberStyles.None, CultureInfo.InvariantCulture, out int v) && v >= min && v <= max ? v : throw new UsageException($"bad {what} value '{text}'");
    private static string ReverseName(string text)
    {
        if (!IPAddress.TryParse(text, out var ip)) throw new UsageException($"invalid address '{text}'");
        byte[] bytes = ip.GetAddressBytes();
        return ip.AddressFamily == AddressFamily.InterNetwork
            ? string.Join(".", Enumerable.Reverse(bytes)) + ".in-addr.arpa."
            : string.Join(".", Enumerable.Reverse(Convert.ToHexString(bytes).ToLowerInvariant())) + ".ip6.arpa.";
    }

    /// Order: @server, then the first entry of WK_DNS, then the first nameserver in /etc/resolv.conf.
    private static IPAddress? ServerAddress(string? at)
    {
        if (at is not null)
        {
            if (IPAddress.TryParse(at, out var lit)) return lit;
            try { return Dns.GetHostAddresses(at).FirstOrDefault(); } catch (SocketException) { return null; }
        }
        string? text = (Environment.GetEnvironmentVariable("WK_DNS") ?? "").Split(' ', StringSplitOptions.RemoveEmptyEntries).FirstOrDefault();
        try
        {
            text ??= File.ReadLines("/etc/resolv.conf").Select(l => l.Split(new[] { ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries))
                .Where(p => p.Length >= 2 && p[0] == "nameserver").Select(p => p[1]).FirstOrDefault();
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
        return text is not null && IPAddress.TryParse(text, out var ip) ? ip : null;
    }

    private static byte[] BuildQuery(int id, Question q)
    {
        var m = new List<byte>();
        Put16(m, id); Put16(m, 0x0100); Put16(m, 1); Put16(m, 0); Put16(m, 0); Put16(m, 1); // RD; QD, AN, NS, AR=1 (OPT)
        if (q.Name == ".") m.Add(0);
        else
        {
            if (q.Name.TrimEnd('.').Length + 2 > 255) throw new UsageException($"name '{q.Name}' is too long");
            foreach (string label in q.Name.TrimEnd('.').Split('.'))
            {
                if (label.Length is 0 or > 63 || label.Any(c => c < 33 || c > 126 || c == '\\'))
                    throw new UsageException($"invalid name '{q.Name}'");
                m.Add((byte)label.Length);
                m.AddRange(Encoding.ASCII.GetBytes(label));
            }
            m.Add(0);
        }
        Put16(m, q.Type); Put16(m, 1); // class IN
        m.Add(0); Put16(m, 41); Put16(m, 1232); Put16(m, 0); Put16(m, 0); Put16(m, 0); // OPT: root, size, ext-rcode/version, flags, RDLENGTH
        return m.ToArray();
    }

    private static void Put16(List<byte> m, int v) => m.AddRange(new[] { (byte)(v >> 8), (byte)v });
    /// One query over UDP, or over TCP with 2-byte length framing. Null on timeout, socket error or a bad reply.
    private static Reply? Exchange(IPEndPoint ep, SocketType type, byte[] query, int id, Question q, int timeoutMs)
    {
        bool udp = type == SocketType.Dgram;
        using var s = new Socket(ep.AddressFamily, type, udp ? ProtocolType.Udp : ProtocolType.Tcp);
        var clock = Stopwatch.StartNew();
        try
        {
            if (udp) s.Connect(ep);
            else if (!s.ConnectAsync(ep).Wait(timeoutMs)) return null;
            s.SendTimeout = s.ReceiveTimeout = timeoutMs;
            if (!udp)
            {
                var framed = new byte[query.Length + 2];
                BinaryPrimitives.WriteUInt16BigEndian(framed, (ushort)query.Length);
                query.CopyTo(framed, 2);
                s.Send(framed);
                var len = new byte[2];
                ReadExact(s, len);
                var msg = new byte[BinaryPrimitives.ReadUInt16BigEndian(len)];
                ReadExact(s, msg);
                return Parse(msg, id, q);
            }
            s.Send(query);
            var buf = new byte[65535];
            while (clock.ElapsedMilliseconds < timeoutMs)
            {
                s.ReceiveTimeout = (int)(timeoutMs - clock.ElapsedMilliseconds);
                Reply? reply = Parse(buf[..s.Receive(buf)], id, q); // stray or forged datagrams are skipped
                if (reply is not null) return reply;
            }
            return null;
        }
        catch (Exception e) when (e is SocketException or IOException or AggregateException) { return null; }
    }

    private static void ReadExact(Socket s, byte[] buf)
    {
        for (int got = 0; got < buf.Length;)
        {
            int n = s.Receive(buf, got, buf.Length - got, SocketFlags.None);
            if (n == 0) throw new IOException("connection closed");
            got += n;
        }
    }

    /// Null for anything that is not the reply to this query (wrong id, question, or malformed).
    private static Reply? Parse(byte[] m, int id, Question q)
    {
        try
        {
            if (m.Length < 12 || U16(m, 0) != id) return null;
            int flags = U16(m, 2);
            if ((flags & 0x8000) == 0 || U16(m, 4) != 1) return null;
            int an = U16(m, 6), ns = U16(m, 8), ar = U16(m, 10);
            string qname = ReadName(m, 12, out int pos);
            int qtype = U16(m, pos), qclass = U16(m, pos + 2);
            pos += 4;
            if (qtype != q.Type || qclass != 1 || !qname.Equals(q.Name, StringComparison.OrdinalIgnoreCase)) return null;
            var answers = new List<Rr>();
            for (int i = 0; i < an + ns + ar; i++)
            {
                Rr rr = ReadRr(m, ref pos);
                if (i < an) answers.Add(rr);
            }
            return new Reply(flags, ns, ar, answers);
        }
        catch (FormatException) { return null; }
    }

    private static void Need(byte[] m, int pos, int n) { if (pos < 0 || n < 0 || pos > m.Length - n) throw new FormatException("truncated message"); }
    private static int U16(byte[] m, int pos) { Need(m, pos, 2); return (m[pos] << 8) | m[pos + 1]; }
    private static uint U32(byte[] m, int pos) { Need(m, pos, 4); return BinaryPrimitives.ReadUInt32BigEndian(m.AsSpan(pos)); }
    /// Reads a possibly compressed name. A pointer must point strictly backwards, and hops are capped.
    private static string ReadName(byte[] m, int start, out int next)
    {
        var sb = new StringBuilder();
        int pos = start, hops = 0;
        next = -1;
        while (true)
        {
            Need(m, pos, 1);
            int len = m[pos];
            if ((len & 0xC0) == 0xC0)
            {
                Need(m, pos, 2);
                int target = ((len & 0x3F) << 8) | m[pos + 1];
                if (target >= pos || ++hops > 127) throw new FormatException("bad compression pointer");
                if (next < 0) next = pos + 2;
                pos = target;
            }
            else if ((len & 0xC0) != 0) throw new FormatException("bad label type");
            else if (len == 0) { if (next < 0) next = pos + 1; break; }
            else
            {
                Need(m, pos + 1, len);
                foreach (byte b in m.AsSpan(pos + 1, len)) AppendByte(sb, b);
                sb.Append('.');
                if (sb.Length > 255) throw new FormatException("name too long");
                pos += 1 + len;
            }
        }
        return sb.Length == 0 ? "." : sb.ToString();
    }

    private static void AppendByte(StringBuilder sb, byte b)
    {
        if (b is (byte)'.' or (byte)'\\' or (byte)'"') sb.Append('\\').Append((char)b);
        else if (b < 32 || b > 126) sb.Append('\\').Append(b.ToString("D3", CultureInfo.InvariantCulture));
        else sb.Append((char)b);
    }

    private static Rr ReadRr(byte[] m, ref int pos)
    {
        string owner = ReadName(m, pos, out pos);
        int type = U16(m, pos), rdlen = U16(m, pos + 8), end = pos + 10 + rdlen;
        uint ttl = U32(m, pos + 4);
        Need(m, pos + 10, rdlen);
        string data = RData(m, type, pos + 10, end);
        pos = end;
        return new Rr(owner, type, ttl, data);
    }

    private static string RData(byte[] m, int type, int p, int end)
    {
        switch (type)
        {
            case 1 when end - p == 4: return new IPAddress(m.AsSpan(p, 4)).ToString();
            case 28 when end - p == 16: return new IPAddress(m.AsSpan(p, 16)).ToString();
            case 2 or 5 or 12: return RdName(m, p, end);
            case 15 when end - p >= 3: return $"{U16(m, p)} {RdName(m, p + 2, end)}";
            case 16:
                var parts = new List<string>();
                for (int k = p; k < end; k += 1 + m[k])
                {
                    if (k + 1 + m[k] > end) throw new FormatException("TXT overrun");
                    var sb = new StringBuilder("\"");
                    foreach (byte b in m.AsSpan(k + 1, m[k])) AppendByte(sb, b);
                    parts.Add(sb.Append('"').ToString());
                }
                return string.Join(" ", parts);
            case 6:
                string mname = ReadName(m, p, out int q1), rname = ReadName(m, q1, out int q2);
                if (q2 + 20 > end) throw new FormatException("SOA overrun");
                return $"{mname} {rname} {U32(m, q2)} {U32(m, q2 + 4)} {U32(m, q2 + 8)} {U32(m, q2 + 12)} {U32(m, q2 + 16)}";
            default: return $"\\# {end - p} {Convert.ToHexString(m, p, end - p)}";
        }
    }

    private static string RdName(byte[] m, int p, int end) => ReadName(m, p, out int next) is var n && next <= end ? n : throw new FormatException("name outside rdata");
    private static string TypeName(int t) => Types.FirstOrDefault(kv => kv.Value == t).Key ?? "TYPE" + t;

    private static void PrintFull(IPEndPoint ep, string transport, Question q, int id, Reply r, long ms)
    {
        int rc = r.Flags & 0xF;
        string rcode = rc < Rcodes.Length ? Rcodes[rc] : "RCODE" + rc;
        var sb = new StringBuilder();
        string flags = string.Join(" ", new[] { (0x8000, "qr"), (0x0400, "aa"), (0x0200, "tc"), (0x0100, "rd"), (0x0080, "ra") }.Where(x => (r.Flags & x.Item1) != 0).Select(x => x.Item2));
        sb.AppendLine($"; <<>> wktools dig <<>> {q.Name} {TypeName(q.Type)}");
        sb.AppendLine($";; ->>HEADER<<- opcode: QUERY, status: {rcode}, id: {id}");
        sb.AppendLine($";; flags: {flags}; QUERY: 1, ANSWER: {r.Answers.Count}, AUTHORITY: {r.NsCount}, ADDITIONAL: {r.ArCount}");
        sb.AppendLine($"\n;; QUESTION SECTION:\n;{q.Name}\tIN\t{TypeName(q.Type)}");
        if (r.Answers.Count > 0)
        {
            sb.AppendLine("\n;; ANSWER SECTION:");
            foreach (var rr in r.Answers) sb.AppendLine($"{rr.Owner}\t{rr.Ttl}\tIN\t{TypeName(rr.Type)}\t{rr.Data}");
        }
        sb.AppendLine($"\n;; Query time: {ms} msec\n;; SERVER: {ep.Address}#{ep.Port}({ep.Address}) ({transport})");
        Console.Write(sb.ToString());
    }
}
