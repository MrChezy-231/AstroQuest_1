package com.astrobotquest.vrhost;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * Mods: each is a folder AstroMobile/mods/NAME holding files under the same paths as in the game
 * (data/...). The emulator reads a file from games/CUSA12392-mods in place of the game's own, so
 * before the game starts the files of the mods that are on are copied there. What was copied is
 * written down, so that it alone is taken out again; files put there by hand are left.
 */
final class Mods {
    private static final String LIST = ".astromobile-mods";

    private Mods() {}

    /** The mods there are, by name. */
    static List<File> list(File base) {
        List<File> found = new ArrayList<>();
        File[] folders = new File(base, "mods").listFiles(File::isDirectory);
        if (folders != null) {
            Arrays.sort(folders);
            found.addAll(Arrays.asList(folders));
        }
        return found;
    }

    /** Where two mods have the same file, the first by name gets its way. */
    static void apply(File base, Predicate<String> on) throws IOException {
        new File(base, "mods").mkdirs();
        File target = new File(base, "games/CUSA12392-mods");
        File written = new File(target, LIST);
        if (written.isFile()) {
            for (String path : Files.readAllLines(written.toPath(), StandardCharsets.UTF_8)) {
                File copy = new File(target, path);
                if (path.isEmpty() || path.contains("..") || !copy.isFile()) continue;
                Files.delete(copy.toPath());
                // Folders left empty go too.
                File folder = copy.getParentFile();
                while (folder != null && !folder.equals(target) && folder.delete()) {
                    folder = folder.getParentFile();
                }
            }
            Files.delete(written.toPath());
        }
        for (File mod : list(base)) {
            if (on.test(mod.getName())) copy(new File(mod, "data"), "data", target, written);
        }
    }

    private static void copy(File from, String path, File target, File written)
            throws IOException {
        File[] files = from.listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = path + "/" + file.getName();
            if (file.isDirectory()) {
                copy(file, name, target, written);
                continue;
            }
            File copy = new File(target, name);
            if (copy.exists()) continue;
            copy.getParentFile().mkdirs();
            Files.write(written.toPath(), (name + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            Files.copy(file.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
