package copper.smelter;

import org.gradle.api.GradleException;
import org.gradle.api.logging.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Manages version-keyed cached game and loader JARs under {@code $GRADLE_USER_HOME/caches/smelter/}.
 */
public final class GameCacheManager {

    private static final String USER_AGENT = "Copper-Smelter/0.1.0 (+https://github.com/MDTCopper/smelter)";
    private static final String MINDUSTRY_RELEASE_BASE =
            "https://github.com/Anuken/Mindustry/releases/download/";
    private static final int MAX_REDIRECTS = 5;

    private final File cacheDir;

    public GameCacheManager(File gradleUserHomeDir) {
        this.cacheDir = new File(gradleUserHomeDir, "caches/smelter");
    }

    public File getCacheDir() {
        return cacheDir;
    }

    public File loaderJar(String loaderVersion) {
        return new File(cacheDir, "loader-" + sanitize(loaderVersion) + ".jar");
    }

    public File clientJar(String gameVersion) {
        return new File(cacheDir, "Mindustry-" + sanitize(gameVersion) + ".jar");
    }

    public File serverJar(String gameVersion) {
        return new File(cacheDir, "server-" + sanitize(gameVersion) + ".jar");
    }

    public File ensureLoaderCached(File resolvedStandaloneJar, String loaderVersion, Logger logger) {
        File target = loaderJar(loaderVersion);
        if (target.isFile() && target.length() > 0) {
            return target;
        }
        if (resolvedStandaloneJar == null || !resolvedStandaloneJar.isFile()) {
            throw new GradleException("Failed to resolve loader standalone JAR for version: " + loaderVersion);
        }
        copyAtomic(resolvedStandaloneJar.toPath(), target.toPath());
        logger.lifecycle("Cached loader {} -> {}", loaderVersion, target.getAbsolutePath());
        return target;
    }

    public File ensureGameJarCached(String gameVersion, boolean server, Logger logger) {
        File target = server ? serverJar(gameVersion) : clientJar(gameVersion);
        if (target.isFile() && target.length() > 0) {
            return target;
        }
        String asset = server ? "server-release.jar" : "Mindustry.jar";
        String url = MINDUSTRY_RELEASE_BASE + gameVersion + "/" + asset;
        downloadAtomic(url, target.toPath(), logger);
        return target;
    }

    private void copyAtomic(Path source, Path target) {
        Path tmp = null;
        try {
            Files.createDirectories(target.getParent());
            tmp = Files.createTempFile(target.getParent(), target.getFileName().toString() + ".", ".tmp");
            Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomic(tmp, target);
            tmp = null;
        } catch (IOException e) {
            throw new GradleException("Failed to cache file to " + target + ": " + e.getMessage(), e);
        } finally {
            deleteQuietly(tmp);
        }
    }

    private void downloadAtomic(String initialUrl, Path target, Logger logger) {
        Path tmp = null;
        try {
            Files.createDirectories(target.getParent());
            tmp = Files.createTempFile(target.getParent(), target.getFileName().toString() + ".", ".tmp");
            logger.lifecycle("Downloading {} -> {}", initialUrl, target.toAbsolutePath());

            String currentUrl = initialUrl;
            for (int redirects = 0; redirects < MAX_REDIRECTS; redirects++) {
                URL url = URI.create(currentUrl).toURL();
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setConnectTimeout(30_000);
                conn.setReadTimeout(120_000);

                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307
                        || code == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (location == null || location.isEmpty()) {
                        throw new GradleException("Redirect with no Location header from " + currentUrl);
                    }
                    currentUrl = URI.create(currentUrl).resolve(location).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    conn.disconnect();
                    throw new GradleException("HTTP " + code + " downloading " + currentUrl);
                }

                try (InputStream in = conn.getInputStream()) {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    conn.disconnect();
                }
                moveAtomic(tmp, target);
                tmp = null;
                logger.lifecycle("Cached {}", target.toAbsolutePath());
                return;
            }
            throw new GradleException("Too many redirects downloading " + initialUrl);
        } catch (IOException e) {
            throw new GradleException("Failed to download " + initialUrl + ": " + e.getMessage(), e);
        } finally {
            deleteQuietly(tmp);
        }
    }

    private static void moveAtomic(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
            }
        }
    }

    private static String sanitize(String version) {
        return version.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
