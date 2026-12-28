package com.g2ray.gradle;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

@DisableCachingByDefault(because = "Native bundle verification must inspect the current local artifacts")
public abstract class VerifyRemoteHelperTask extends DefaultTask {
    @Internal
    public abstract DirectoryProperty getHelperDirectory();

    @Internal
    public abstract RegularFileProperty getMetadataFile();

    @Internal
    public abstract DirectoryProperty getSourceDirectory();

    @Input
    public String getHelperPath() {
        return getHelperDirectory().getAsFile().get().getAbsolutePath();
    }

    @Input
    public String getMetadataPath() {
        return getMetadataFile().getAsFile().get().getAbsolutePath();
    }

    @Input
    public String getSourcePath() {
        return getSourceDirectory().getAsFile().get().getAbsolutePath();
    }

    @TaskAction
    public void verify() throws Exception {
        Properties metadata = new Properties();
        try (InputStream input = Files.newInputStream(Path.of(getMetadataPath()))) {
            metadata.load(input);
        }
        Path source = Path.of(getSourcePath());
        check(source.resolve("main.go"), metadata, "remote.main.sha256");
        check(source.resolve("api.go"), metadata, "remote.api.sha256");
        for (String abi : new String[] {"arm64-v8a", "armeabi-v7a", "x86_64"}) {
            check(Path.of(getHelperPath()).resolve(abi).resolve("libg2ray_remote.so"),
                metadata, "remote." + abi + ".sha256");
        }
    }

    private static void check(Path file, Properties metadata, String key) throws Exception {
        if (!Files.isRegularFile(file) || !sha256(file).equalsIgnoreCase(metadata.getProperty(key, "").trim())) {
            throw new GradleException("The Codespace update helper is missing or outdated (" + file.getFileName()
                + "); run scripts/build-remote-helper.sh");
        }
    }

    private static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }
}
