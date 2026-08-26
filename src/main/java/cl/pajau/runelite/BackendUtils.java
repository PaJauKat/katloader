package cl.pajau.runelite;

import com.google.gson.Gson;
import com.sun.jna.platform.win32.Crypt32Util;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.RuneLite;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

@Slf4j
public class BackendUtils {

    private static final Gson gson = new Gson();

    public static String obtainLocalToken() {
        File katFolder = new File(RuneLite.RUNELITE_DIR, "kat");
        if (!katFolder.exists()) {
            return null;
        }

        File tokenFile = new File(katFolder, "token.dat");
        if (!tokenFile.exists()) {
            return null;
        }

        try {
            byte[] encryptedData = Files.readAllBytes(tokenFile.toPath());
            byte[] decryptedData = Crypt32Util.cryptUnprotectData(encryptedData);
            if (decryptedData == null) {
                return null;
            }
            return new String(decryptedData, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("Failed to read token file", e);
            return null;
        }
    }

    public static boolean verifyWithjaucl(String token) throws IOException, InterruptedException {
        HttpClient httpClient = HttpClient.newHttpClient();
        HttpRequest req = HttpRequest.newBuilder()
                .GET()
                .uri(URI.create("https://api.pajau.cl/api/auth/verify"))
                .header("Authorization", "Bearer " + token)
                .build();
        HttpResponse<String> response = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            log.info("Token verification failed. Response status: {}", response.statusCode());
            return false;
        }
        String responseBody = response.body();
        log.info("Response from api.pajau.cl/verify: {}", responseBody);
        VerifyResponse verifyRes = gson.fromJson(responseBody, VerifyResponse.class);

        if (verifyRes != null && verifyRes.isValid() && verifyRes.getUserData() != null) {
            String username = verifyRes.getUserData().getUsername();
            String discordId = verifyRes.getUserData().getDiscordId();
            log.info("User verified successfully: {} ({})", username, discordId);
            return true;
        }
        return false;
    }

    @Setter
    @Getter
    public static class VerifyResponse {
        private boolean valid;
        private UserData userData;
    }

    @Setter
    @Getter
    public static class UserData {
        private String discordId;
        private String username;
        private long iat;
        private long exp;
    }
}
