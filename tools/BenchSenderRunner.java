package tools;

import dev.carbridge.probe.domain.HapPairingStore;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.RtspSession;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Base64;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal standalone JVM driver that runs the actual compiled {@link RtspSession}
 * over real TCP/UDP sockets against a live CarPlay receiver (e.g. {@code carplay_bench_receiver.py}).
 */
public final class BenchSenderRunner {

    private static HapPairingStore fileStore(final File file) {
        return new HapPairingStore() {
            @Override
            public synchronized Credential load() {
                if (!file.exists()) return null;
                Properties p = new Properties();
                try (FileInputStream fis = new FileInputStream(file)) {
                    p.load(fis);
                    String clientId = p.getProperty("clientPairingId");
                    String seedB64 = p.getProperty("clientEdSeed");
                    String accId = p.getProperty("accessoryId");
                    String ltpkB64 = p.getProperty("accessoryLtpk");
                    int hkp = Integer.parseInt(p.getProperty("preferredHkp", "3"));
                    if (clientId == null || seedB64 == null) return null;
                    byte[] seed = Base64.getDecoder().decode(seedB64);
                    byte[] ltpk = (ltpkB64 != null && !ltpkB64.isEmpty())
                        ? Base64.getDecoder().decode(ltpkB64)
                        : null;
                    return new Credential(clientId, seed, accId, ltpk, hkp);
                } catch (Exception e) {
                    return null;
                }
            }

            @Override
            public synchronized void save(Credential cred) {
                if (cred == null) {
                    clear();
                    return;
                }
                if (file.getParentFile() != null) {
                    file.getParentFile().mkdirs();
                }
                Properties p = new Properties();
                p.setProperty("clientPairingId", cred.clientPairingId);
                p.setProperty("clientEdSeed", Base64.getEncoder().encodeToString(cred.getClientEdSeedCopy()));
                if (cred.accessoryId != null) {
                    p.setProperty("accessoryId", cred.accessoryId);
                }
                byte[] ltpk = cred.getAccessoryLtpkCopy();
                if (ltpk != null) {
                    p.setProperty("accessoryLtpk", Base64.getEncoder().encodeToString(ltpk));
                }
                p.setProperty("preferredHkp", String.valueOf(cred.preferredHkp));
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    p.store(fos, "CarBridge Bench HAP Pairing Store");
                } catch (Exception ignored) {}
            }

            @Override
            public synchronized void clear() {
                if (file.exists()) {
                    file.delete();
                }
            }
        };
    }

    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int port = 7000;
        String localIp = "127.0.0.1";
        boolean baseline = true;
        boolean deferSetup = false;
        long durationMs = 4500L;
        String pairingFile = "";

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--host":
                    host = args[++i];
                    break;
                case "--port":
                    port = Integer.parseInt(args[++i]);
                    break;
                case "--local-ip":
                    localIp = args[++i];
                    break;
                case "--baseline":
                    baseline = Boolean.parseBoolean(args[++i]);
                    break;
                case "--defer-setup":
                    deferSetup = Boolean.parseBoolean(args[++i]);
                    break;
                case "--duration-ms":
                    durationMs = Long.parseLong(args[++i]);
                    break;
                case "--pairing-file":
                    pairingFile = args[++i];
                    break;
                default:
                    throw new IllegalArgumentException("Unknown flag: " + args[i]);
            }
        }

        final AtomicBoolean canceled = new AtomicBoolean(false);
        final long sleepMs = Math.max(500L, durationMs);
        Thread timer = new Thread(() -> {
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException ignored) {}
            canceled.set(true);
        }, "Bench-Cancel-Timer");
        timer.setDaemon(true);
        timer.start();

        ProbeSession.Log log = (stage, detail) ->
            System.out.println("[" + stage + "] " + detail);

        HapPairingStore store = (pairingFile != null && !pairingFile.isEmpty())
            ? fileStore(new File(pairingFile))
            : HapPairingStore.inMemory();

        final Socket sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), 3000);
        sock.setTcpNoDelay(true);
        sock.setSoTimeout(6000);

        long t0 = System.currentTimeMillis();
        String result;
        try {
            result = RtspSession.run(
                sock.getInputStream(),
                sock.getOutputStream(),
                host,
                port,
                localIp,
                canceled::get,
                log,
                null,      // synthetic fallback VideoFrameSource
                false,     // allowRecordRetry
                false,     // preRecordStreamSetup
                true,      // allowHapEncryption
                false,     // skipPairSetup
                true,      // useCarPlaySessionSetup
                ms -> {
                    try { sock.setSoTimeout(ms); } catch (Exception ignored) {}
                },
                store,
                null,      // videoSourceFactory
                baseline,  // forceBaselineSingleDisplay
                deferSetup,
                null       // onSessionSetupSuccess
            );
        } finally {
            try { sock.close(); } catch (Exception ignored) {}
        }
        long elapsed = System.currentTimeMillis() - t0;
        System.out.println("[BENCH_RESULT] status=" + result + " elapsed_ms=" + elapsed);
    }
}
