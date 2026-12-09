package org.ry007.agent.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Файл с атомарной записью (временный файл + переименование): обрыв записи не оставляет половину данных. */
public final class TextFile {
    private final File file;

    public TextFile(File file) {
        this.file = file;
    }

    /** @return текст или null, если файла нет или он не читается */
    public synchronized String read() {
        try {
            if (!file.isFile()) return null;
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    public synchronized void write(String text) throws IOException {
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdirs " + dir);
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public synchronized void delete() {
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
