package kr.kivilab.appbot.skillhistory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.regex.Pattern;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * Fixed-format, offline writer for a bare Git history per skill. Only app-owned paths, one known
 * branch, one snapshot file and loose objects are supported; imported bytes are never Git metadata.
 * No external Git binary, shell, config reader, checkout, or remote transport is involved.
 */
public final class LocalSkillGit {
    public static final int MAX_SNAPSHOT = 256 * 1024;
    private static final byte[] TREE_PREFIX = utf8("100644 skill.json\0");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,62}(/[A-Za-z0-9][A-Za-z0-9._-]{0,62})?");
    private static final Pattern OID = Pattern.compile("[a-f0-9]{40}");
    private final Path repo;

    public LocalSkillGit(Path privateRoot, String id) {
        if (!validId(id)) throw new IllegalArgumentException("Invalid skill ID");
        String filename = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(id.getBytes(StandardCharsets.UTF_8));
        this.repo = privateRoot.resolve(filename + ".git");
    }

    public static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    /** An immutable revision reference with a defensive copy of the payload. */
    public static final class Snapshot {
        public final String head;
        private final byte[] content;

        private Snapshot(String head, byte[] content) {
            this.head = head;
            this.content = content.clone();
        }

        public byte[] bytes() { return content.clone(); }
    }

    public Snapshot load() throws IOException {
        String head = readHead();
        if (head == null) return null;
        String commit = new String(readObject(head, "commit", 2048), StandardCharsets.UTF_8);
        if (commit.length() < 46 || !commit.startsWith("tree ") || commit.charAt(45) != '\n')
            throw new IOException("Invalid local skill history commit");
        byte[] tree = readObject(commit.substring(5, 45), "tree", TREE_PREFIX.length + 20);
        if (tree.length != TREE_PREFIX.length + 20 ||
            !Arrays.equals(Arrays.copyOf(tree, TREE_PREFIX.length), TREE_PREFIX))
            throw new IOException("Invalid local skill history tree");
        byte[] data = readObject(hex(Arrays.copyOfRange(tree, TREE_PREFIX.length, tree.length)), "blob", MAX_SNAPSHOT);
        return new Snapshot(head, data);
    }

    /** Compare-and-save. A stale editor/preview never overwrites newer history. */
    public String save(String expectedHead, byte[] payload) throws IOException {
        if (payload == null || payload.length == 0 || payload.length > MAX_SNAPSHOT)
            throw new IOException("Invalid skill snapshot size");
        byte[] data = payload.clone();
        synchronized (LocalSkillGit.class) {
            Files.createDirectories(repo.resolve("objects"));
            Files.createDirectories(repo.resolve("refs/heads"));
            try (FileChannel guard = FileChannel.open(repo.resolve("history.lock"), StandardOpenOption.CREATE,
                                                     StandardOpenOption.WRITE);
                 FileLock ignored = guard.lock()) {
                Snapshot current = load();
                String oldHead = current == null ? null : current.head;
                if (!java.util.Objects.equals(expectedHead, oldHead))
                    throw new IOException("Skill history changed; reopen the editor or preview");
                if (current != null && Arrays.equals(current.content, data)) return oldHead;
                writeIfAbsent(repo.resolve("HEAD"), utf8("ref: refs/heads/main\n"));
                writeIfAbsent(repo.resolve("config"), utf8("[core]\n\trepositoryformatversion = 0\n\tbare = true\n"));
                byte[] blob = writeObject("blob", data);
                byte[] tree = writeObject("tree", join(TREE_PREFIX, blob));
                String parent = oldHead == null ? "" : "parent " + oldHead + "\n";
                String actor = "WKAppBot Local <local@localhost> " + (System.currentTimeMillis() / 1000L) + " +0000\n";
                byte[] commit = writeObject("commit", utf8("tree " + hex(tree) + "\n" + parent +
                    "author " + actor + "committer " + actor + "\nSave local skill snapshot\n"));
                String head = hex(commit);
                atomicWrite(repo.resolve("refs/heads/main"), utf8(head + "\n"));
                return head;
            }
        }
    }

    private String readHead() throws IOException {
        Path ref = repo.resolve("refs/heads/main");
        if (Files.notExists(ref, LinkOption.NOFOLLOW_LINKS)) return null;
        try (InputStream input = Files.newInputStream(ref)) {
            String oid = new String(readBounded(input, 64), StandardCharsets.UTF_8).trim();
            if (!OID.matcher(oid).matches()) throw new IOException("Invalid local skill history ref");
            return oid;
        }
    }

    private byte[] writeObject(String kind, byte[] value) throws IOException {
        byte[] raw = join(utf8(kind + " " + value.length + "\0"), value);
        byte[] digest = sha1(raw);
        Path path = objectPath(hex(digest));
        if (Files.exists(path)) {
            if (!Arrays.equals(value, readObject(hex(digest), kind, value.length)))
                throw new IOException("Local skill history object differs");
            return digest;
        }
        Files.createDirectories(path.getParent());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (DeflaterOutputStream zip = new DeflaterOutputStream(output)) { zip.write(raw); }
        atomicWrite(path, output.toByteArray());
        return digest;
    }

    private byte[] readObject(String oid, String kind, int limit) throws IOException {
        byte[] raw;
        try (InputStream file = Files.newInputStream(objectPath(oid));
             InputStream zip = new InflaterInputStream(file)) {
            raw = readBounded(zip, limit + 32);
        }
        int boundary = 0;
        while (boundary < raw.length && raw[boundary] != 0) boundary++;
        if (boundary >= raw.length || raw.length - boundary - 1 > limit ||
            !new String(raw, 0, boundary, StandardCharsets.UTF_8).equals(kind + " " + (raw.length - boundary - 1)) ||
            !hex(sha1(raw)).equals(oid)) throw new IOException("Corrupt local skill history object");
        return Arrays.copyOfRange(raw, boundary + 1, raw.length);
    }

    private Path objectPath(String oid) throws IOException {
        if (!OID.matcher(oid).matches()) throw new IOException("Invalid local object ID");
        return repo.resolve("objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
    }

    public static byte[] readBounded(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        for (int n; (n = input.read(chunk)) != -1;) {
            if (n > limit - out.size()) throw new IOException("Skill snapshot exceeds the size limit");
            out.write(chunk, 0, n);
        }
        return out.toByteArray();
    }

    private static void writeIfAbsent(Path file, byte[] data) throws IOException {
        if (!Files.exists(file)) atomicWrite(file, data);
    }

    private static void atomicWrite(Path file, byte[] data) throws IOException {
        Path part = Files.createTempFile(file.getParent(), "wk-skill-", ".part");
        try {
            try (FileChannel out = FileChannel.open(part, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) out.write(buffer);
                out.force(true);
            }
            Files.move(part, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static byte[] join(byte[] a, byte[] b) {
        byte[] joined = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, joined, a.length, b.length);
        return joined;
    }

    private static byte[] sha1(byte[] value) {
        try { return MessageDigest.getInstance("SHA-1").digest(value); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    private static String hex(byte[] value) {
        StringBuilder out = new StringBuilder(value.length * 2);
        for (byte b : value) {
            out.append(Character.forDigit((b & 255) >>> 4, 16));
            out.append(Character.forDigit(b & 15, 16));
        }
        return out.toString();
    }
}
