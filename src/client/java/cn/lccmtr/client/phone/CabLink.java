package cn.lccmtr.client.phone;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Shared by the Android app and Fabric client. A new, manually verified link for each connection. */
public final class CabLink {
    public static final int PORT = 39051;
    public static final String DISCOVER = "LCCMTR-CAB/1?";
    public static final String HELLO = "LCCMTR-CAB/1 ";
    private final DataInputStream in;
    private final DataOutputStream out;
    private final SecretKeySpec sendKey, receiveKey;
    private long sent, received;
    public final String code;

    public static boolean local(InetAddress address) {
        return address.isSiteLocalAddress() || address.isLinkLocalAddress() || address.isLoopbackAddress();
    }

    public CabLink(Socket socket, boolean server) throws IOException, GeneralSecurityException {
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(2500);
        in = new DataInputStream(socket.getInputStream());
        out = new DataOutputStream(socket.getOutputStream());
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        java.security.KeyPair pair = generator.generateKeyPair();
        byte[] own = pair.getPublic().getEncoded();
        // Commit before revealing keys so neither peer can adapt its key to a displayed code.
        write(hash("commit", own));
        byte[] commitment = read(32);
        write(own);
        byte[] peer = read(128);
        if (!MessageDigest.isEqual(commitment, hash("commit", peer))) throw new IOException("Key mismatch");
        KeyAgreement exchange = KeyAgreement.getInstance("ECDH");
        exchange.init(pair.getPrivate());
        exchange.doPhase(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(peer)), true);
        byte[] secret = hash("cab-v1", exchange.generateSecret(), server ? own : peer, server ? peer : own);
        code = String.format(Locale.ROOT, "%08d", (ByteBuffer.wrap(hash("compare", secret)).getLong() & Long.MAX_VALUE) % 100000000);
        sendKey = new SecretKeySpec(hash(server ? "hud" : "input", secret), "AES");
        receiveKey = new SecretKeySpec(hash(server ? "input" : "hud", secret), "AES");
    }

    private static byte[] hash(String purpose, byte[]... parts) throws GeneralSecurityException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(purpose.getBytes(StandardCharsets.UTF_8));
        for (byte[] part : parts) digest.update(part);
        return digest.digest();
    }

    private void write(byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
        out.flush();
    }

    private byte[] read(int maxBytes) throws IOException {
        int length = in.readInt();
        if (length <= 0 || length > maxBytes) throw new IOException("Bad frame length");
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }

    private static byte[] crypt(int mode, SecretKeySpec key, long index, byte[] input) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        byte[] nonce = ByteBuffer.allocate(12).putInt(0).putLong(index).array();
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        return cipher.doFinal(input);
    }

    public void send(String text) throws IOException, GeneralSecurityException {
        write(crypt(Cipher.ENCRYPT_MODE, sendKey, sent++, text.getBytes(StandardCharsets.UTF_8)));
    }

    public String receive(int maxBytes) throws IOException, GeneralSecurityException {
        return new String(crypt(Cipher.DECRYPT_MODE, receiveKey, received++, read(maxBytes + 16)), StandardCharsets.UTF_8);
    }
}
