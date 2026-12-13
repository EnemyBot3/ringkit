package dev.ringkit;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Base64;

/** Round trip against Node's http_ece: "keys" prints our public key and auth; "decrypt" reads node's output. */
public class EceTest {
    public static void main(String[] a) throws Exception {
        if (a[0].equals("keys")) {
            WebPush.Keys k = WebPush.createKeys();
            Files.write(Paths.get("keys.txt"), (k.privateKeyPkcs8() + "\n" + WebPush.base64Url(k.publicKey) + "\n"
                    + WebPush.base64Url(k.authSecret) + "\n").getBytes(StandardCharsets.UTF_8));
            System.out.println("pub=" + WebPush.base64Url(k.publicKey));
        } else {
            String[] keys = new String(Files.readAllBytes(Paths.get("keys.txt")), StandardCharsets.UTF_8).split("\n");
            WebPush.Keys k = WebPush.Keys.restore(keys[0], Base64.getEncoder().encodeToString(WebPush.fromBase64Url(keys[1])),
                    Base64.getEncoder().encodeToString(WebPush.fromBase64Url(keys[2])));
            String[] enc = new String(Files.readAllBytes(Paths.get("enc.txt")), StandardCharsets.UTF_8).split("\n");
            byte[] plain = WebPush.decrypt(Base64.getDecoder().decode(enc[0]), "dh=" + enc[1], "salt=" + enc[2], k);
            System.out.println("decrypted: " + new String(plain, StandardCharsets.UTF_8));
        }
    }
}
