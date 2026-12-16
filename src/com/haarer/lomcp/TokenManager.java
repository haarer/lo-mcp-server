package com.haarer.lomcp;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.SecureRandom;

/**
 * Bearer-token auth, persisted to ~/.config/com.lo.mcpserver/.token. Auth is ON
 * by default; disabled only via -Dlo.mcp.server.auth=false. Mirrors cameo's
 * TokenManager (loopback bind + token = R12).
 */
public class TokenManager {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String TOKEN_FILE_NAME = ".token";
    private static final String AUTH_PREFIX = "Bearer ";
    private static final String CONFIG_DIR_NAME = "com.lo.mcpserver";

    private static volatile TokenManager instance;
    private String token;
    private volatile boolean initialized = false;

    public static TokenManager getInstance() {
        TokenManager local = instance;
        if (local == null) {
            synchronized (TokenManager.class) {
                local = instance;
                if (local == null) { local = new TokenManager(); instance = local; }
            }
        }
        return local;
    }

    private TokenManager() {}

    public String getToken() { ensureInitialized(); return token; }

    public boolean isAuthorized(String authorizationHeader) {
        ensureInitialized();
        if (!isAuthEnabled()) return true;
        return authorizationHeader != null
            && authorizationHeader.startsWith(AUTH_PREFIX)
            && token.equals(authorizationHeader.substring(AUTH_PREFIX.length()).trim());
    }

    private boolean isAuthEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("lo.mcp.server.auth", "true"));
    }

    private void ensureInitialized() {
        if (initialized) return;
        synchronized (this) {
            if (initialized) return;
            File configDir = getOrCreateConfigDir();
            File tokenFile = new File(configDir, TOKEN_FILE_NAME);
            try {
                if (tokenFile.exists() && tokenFile.canRead()) {
                    String existing = Files.readString(tokenFile.toPath()).trim();
                    if (!existing.isEmpty()) {
                        token = existing;
                        initialized = true;
                        OfficeLog.info("Token loaded from " + tokenFile.getAbsolutePath());
                        return;
                    }
                }
                token = generateToken();
                Files.writeString(tokenFile.toPath(), token + System.lineSeparator());
                initialized = true;
                OfficeLog.info("MCP server token generated (first start). Copy into client config: " + token);
                OfficeLog.info("Saved to " + tokenFile.getAbsolutePath());
            } catch (IOException e) {
                token = generateToken();
                initialized = true;
                OfficeLog.warn("Could not persist token to " + tokenFile.getAbsolutePath()
                    + " (" + e.getMessage() + "); using in-memory token for this session.");
            }
        }
    }

    private String generateToken() {
        byte[] randomBytes = new byte[16];
        RANDOM.nextBytes(randomBytes);
        return String.format("%032x", new java.math.BigInteger(1, randomBytes));
    }

    public File getConfigDir() { return getOrCreateConfigDir(); }

    private File getOrCreateConfigDir() {
        String override = System.getProperty("lo.mcp.configDir");
        File configDir = override != null
            ? new File(override)
            : new File(System.getProperty("user.home", "."), ".config" + File.separator + CONFIG_DIR_NAME);
        if (!configDir.exists()) {
            try { configDir.mkdirs(); }
            catch (SecurityException e) { OfficeLog.warn("Cannot create config dir " + configDir + ": " + e.getMessage()); }
        }
        return configDir;
    }
}
