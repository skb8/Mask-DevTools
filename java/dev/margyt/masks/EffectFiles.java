package dev.margyt.masks;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class EffectFiles {
    static final int TEXT_LIMIT = 192 * 1024;
    static final int ASSET_LIMIT = 24 * 1024 * 1024;
    private static final int MAX_ENTRIES = 4000;
    private static final long ZIP_LIMIT = 512L * 1024 * 1024;
    private static final String TEMP_PREFIX = ".maskdevtools-";
    private static final String SCRIPT_EXTENSIONS =
            "|lua|js|mjs|ts|glsl|vert|frag|vsh|fsh|shader|hlsl|metal|";
    private static final String TEXT_EXTENSIONS =
            SCRIPT_EXTENSIONS + "json|xml|yaml|yml|ini|cfg|txt|obj|mtl|gltf|material|sh|";
    private static final String IMAGE_EXTENSIONS = "|png|jpg|jpeg|webp|bmp|gif|";

    static final int SIGNATURE_LENGTH = 12;

    static final class Pack {
        final String location;
        final File root;
        final File directory;
        final long changed;

        Pack(String location, File root, File directory, long changed) {
            this.location = location;
            this.root = root;
            this.directory = directory;
            this.changed = changed;
        }

        String label() {
            return location + "/" + directory.getName();
        }

        String name(File file) {
            return file.getPath().substring(directory.getPath().length() + 1);
        }
    }

    static void discover(String location, File root, List<Pack> result) throws IOException {
        if (root == null) return;
        root = root.getCanonicalFile();
        if (!root.isDirectory()) return;
        File[] children = root.listFiles();
        if (children == null) return;
        for (File directory : children) {
            checkInterrupted();
            if (directory.getName().startsWith(".") || !directory.isDirectory()
                    || !directory.equals(directory.getCanonicalFile())) continue;
            File[] files = directory.listFiles();
            if (files == null || files.length == 0) continue;
            long changed = directory.lastModified();
            for (File file : files) changed = Math.max(changed, file.lastModified());
            result.add(new Pack(location, root, directory, changed));
        }
    }

    static List<File> list(Pack pack) throws IOException {
        if (!pack.directory.equals(pack.directory.getCanonicalFile())
                || !pack.directory.getParentFile().equals(pack.root)
                || !pack.directory.isDirectory()) {
            throw new IOException("Папка эффекта больше недоступна");
        }
        List<File> files = new ArrayList<>();
        collect(pack.directory, files, 0, new int[1]);
        Collections.sort(files, (left, right) -> pack.name(left).compareTo(pack.name(right)));
        return files;
    }

    private static void collect(File directory, List<File> files, int depth,
                                int[] visited) throws IOException {
        if (depth > 24) throw new IOException("Слишком много вложенных папок");
        File[] children = directory.listFiles();
        if (children == null) throw new IOException("Папка недоступна");
        for (File file : children) {
            checkInterrupted();
            if (++visited[0] > MAX_ENTRIES) throw new IOException("В папке более 4000 записей");
            if (file.getName().startsWith(TEMP_PREFIX)
                    || file.getName().indexOf('\\') >= 0
                    || !file.equals(file.getCanonicalFile())) continue;
            if (file.isDirectory()) {
                collect(file, files, depth + 1, visited);
            } else if (file.isFile()) {
                files.add(file);
            }
        }
    }

    static File current(Pack pack, File file) throws IOException {
        if (!file.getPath().startsWith(pack.directory.getPath() + File.separator)
                || !file.equals(file.getCanonicalFile()) || !file.isFile()) {
            throw new IOException("Файл пропал из кэша или путь изменился");
        }
        return file;
    }

    static String extension(File file) {
        String name = file.getName().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1);
    }

    static boolean isText(File file) {
        return TEXT_EXTENSIONS.contains("|" + extension(file) + "|");
    }

    static boolean isImage(File file) {
        return IMAGE_EXTENSIONS.contains("|" + extension(file) + "|");
    }

    static boolean hasAssetSignature(File file, byte[] bytes) {
        switch (extension(file)) {
            case "wav":
                return hasAscii(bytes, 0, "RIFF") && hasAscii(bytes, 8, "WAVE");
            case "ogg":
                return hasAscii(bytes, 0, "OggS");
            case "glb":
                return hasAscii(bytes, 0, "glTF");
            case "dds":
                return hasAscii(bytes, 0, "DDS ");
            case "ktx":
                return hasAscii(bytes, 1, "KTX 11");
            case "ktx2":
                return hasAscii(bytes, 1, "KTX 20");
            default:
                return false;
        }
    }

    private static boolean hasAscii(byte[] bytes, int offset, String signature) {
        if (bytes.length < offset + signature.length()) return false;
        for (int i = 0; i < signature.length(); i++) {
            if (bytes[offset + i] != signature.charAt(i)) return false;
        }
        return true;
    }

    static String utf8(byte[] data) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data)).toString();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 32 && ch != '\t' && ch != '\n' && ch != '\r') {
                throw new IOException("В файле обнаружены двоичные данные");
            }
        }
        return text;
    }

    static byte[] header(File file) throws IOException {
        byte[] data = new byte[SIGNATURE_LENGTH];
        try (InputStream in = new FileInputStream(file)) {
            int position = 0;
            while (position < data.length) {
                int count = in.read(data, position, data.length - position);
                if (count < 0) break;
                position += count;
            }
            return Arrays.copyOf(data, position);
        }
    }

    static byte[] read(File file, int limit) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return read(in, limit);
        }
    }

    static byte[] read(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        copy(in, result, limit);
        return result.toByteArray();
    }

    static long copy(InputStream in, OutputStream out, long limit) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        long total = 0;
        for (int count; (count = in.read(buffer)) != -1;) {
            checkInterrupted();
            total += count;
            if (total > limit) throw new IOException("Превышен лимит размера файла");
            out.write(buffer, 0, count);
        }
        return total;
    }

    static byte[] digest(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static File backup(File directory, File file) {
        byte[] key = digest(file.getPath().getBytes(StandardCharsets.UTF_8));
        StringBuilder name = new StringBuilder();
        for (byte b : key) {
            int value = b & 255;
            name.append(Character.forDigit(value >> 4, 16));
            name.append(Character.forDigit(value & 15, 16));
        }
        return new File(directory, name.toString());
    }

    static boolean hasBackup(File backups, File file) {
        return backup(backups, file).isFile();
    }

    static synchronized boolean replace(Pack pack, File file, File backups, byte[] expected, byte[] data,
                           int limit) throws IOException {
        byte[] original = checkedContents(pack, file, expected, limit);
        if (Arrays.equals(data, original)) return false;
        if (data.length > limit) throw new IOException("Превышен лимит размера файла");
        if (!backups.isDirectory() && !backups.mkdirs()) {
            throw new IOException("Не удалось создать папку резервных копий");
        }
        File backup = backup(backups, file);
        if (!backup.isFile()) writeAtomically(backup, original, null, null, limit);
        writeAtomically(file, data, pack, expected, limit);
        return true;
    }

    static synchronized void restore(Pack pack, File file, File backups, byte[] expected, int limit)
            throws IOException {
        File backup = backup(backups, file);
        byte[] original = read(backup, limit);
        writeAtomically(file, original, pack, expected, limit);
        if (!backup.delete()) throw new IOException("Файл восстановлен, копия осталась");
    }

    private static byte[] checkedContents(Pack pack, File file, byte[] hash, int limit)
            throws IOException {
        byte[] data = read(current(pack, file), limit);
        if (!MessageDigest.isEqual(hash, digest(data))) {
            throw new IOException("TikTok обновил файл. Откройте его заново");
        }
        return data;
    }

    private static void writeAtomically(File target, byte[] data, Pack pack, byte[] expected,
                                        int limit) throws IOException {
        File temporary = File.createTempFile(TEMP_PREFIX, ".tmp", target.getParentFile());
        try {
            try (FileOutputStream out = new FileOutputStream(temporary)) {
                out.write(data);
                out.getFD().sync();
            }
            checkInterrupted();
            if (pack != null) checkedContents(pack, target, expected, limit);
            if (!temporary.renameTo(target)) {
                throw new IOException("Не удалось записать файл в кэш");
            }
        } finally {
            temporary.delete();
        }
    }

    static void exportPack(Pack pack, OutputStream destination) throws IOException {
        List<File> files = list(pack);
        if (files.isEmpty()) throw new IOException("В папке больше нет файлов");
        OutputStream output = new FilterOutputStream(destination) {
            @Override public void close() throws IOException {
                flush();
            }

            @Override public void write(byte[] data, int offset, int length) throws IOException {
                out.write(data, offset, length);
            }
        };
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            long remaining = ZIP_LIMIT;
            for (File file : files) {
                current(pack, file);
                ZipEntry entry = new ZipEntry(pack.name(file));
                entry.setTime(file.lastModified());
                zip.putNextEntry(entry);
                try (InputStream in = new FileInputStream(file)) {
                    remaining -= copy(in, zip, remaining);
                }
                zip.closeEntry();
            }
        }
    }

    private static void checkInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Операция отменена");
    }
}
