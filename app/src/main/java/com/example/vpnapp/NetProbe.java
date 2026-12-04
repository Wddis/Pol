package com.example.vpnapp;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Проверка сети мимо VPN (само приложение исключено из VPN). Вызывать из фонового потока.
 * <p>
 * 1) Напрямую ({@link #run}): открываются ли зарубежные и российские сайты. Если российские
 * открываются, а зарубежные нет — оператор может использовать «белый список».
 * Этот же результат используется как эталон «обычного интернета» для обхода DPI.
 * <p>
 * 2) Через SOCKS обхода DPI ({@link #bypassQuality}) — так же, как пойдёт трафик телефона:
 * DNS через 1.1.1.1 (такой DNS у телефона при обходе DPI), соединение по IP через SOCKS
 * (как tun2socks), TLS с SNI, запрос и чтение ответа. Ответа на рукопожатие мало: нужно получить
 * {@link #ENOUGH_BYTES} данных или весь ответ, иначе «замороженное» соединение сошло бы за рабочее.
 * Проверяются заблокированные в РФ сайты (соцсети) и обычные — зарубежные и российские.
 * Заодно — DNS так, как его делает телефон: UDP-запрос к 1.1.1.1 через SOCKS5 UDP ASSOCIATE
 * того же ByeDPI. Без него у телефона нет интернета, хотя сайты по IP открываются.
 * <p>
 * 3) Сторож после подключения ({@link #bypassHealth}): тот же DNS через SOCKS и один сайт.
 */
final class NetProbe {

    enum Result {
        /** Зарубежные сайты открываются. */
        OK,
        /** Российские открываются, зарубежные нет: похоже на «белые списки». */
        WHITELIST,
        /** Не открывается ничего. */
        OFFLINE
    }

    /** Итог прямой проверки. */
    static final class Direct {
        final Result result;
        final BypassSearch.Score score;

        Direct(Result result, BypassSearch.Score score) {
            this.result = result;
            this.score = score;
        }
    }

    private static final class Site {
        final String name;
        final String host;
        final String path;

        Site(String name, String host, String path) {
            this.name = name;
            this.host = host;
            this.path = path;
        }
    }

    // Сайты, заблокированные в РФ по DPI/имени: напрямую не открываются, а через рабочий
    // обход DPI отвечают. По ним видно, что стратегия реально бьёт фильтр. Соцсети — первыми.
    private static final Site[] BLOCKED = {
            new Site("instagram", "www.instagram.com", "/"),
            new Site("facebook", "www.facebook.com", "/"),
            new Site("x", "x.com", "/"),
            new Site("rutracker", "rutracker.org", "/"),
    };
    private static final Site[] FOREIGN = {
            new Site("google", "www.google.com", "/generate_204"),
            new Site("cloudflare", "www.cloudflare.com", "/cdn-cgi/trace"),
            new Site("wikipedia", "www.wikipedia.org", "/"),
    };
    // Через обход DPI идёт ВЕСЬ трафик телефона, поэтому российские сайты проверяем и через него
    private static final Site[] LOCAL = {
            new Site("ya", "ya.ru", "/"),
            new Site("vk", "vk.com", "/"),
            new Site("gosuslugi", "www.gosuslugi.ru", "/"),
    };

    private static final int CONNECT_TIMEOUT_MS = 6_000;
    // С запасом на цепочки: --auto -T 4 в ядре Android 4.x срабатывает на ближайшем повторе
    // пакета после 4 с (фактически 4–7 с), затем переподключение через сильную стратегию
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final long SITE_DEADLINE_MS = 20_000;
    // Больше ~16 КБ, после которых ТСПУ «замораживает» часть соединений к зарубежным хостингам
    static final int ENOUGH_BYTES = 20 * 1024;
    /**
     * DNS-серверы для телефона при обходе DPI, по предпочтению: зарубежные (не подменяют ответы),
     * затем Яндекс. Берётся первый, который отвечает через обход (UDP через SOCKS ByeDPI): в 0.8.8
     * оператор перестал пропускать UDP-DNS к 1.1.1.1, и все стратегии считались нерабочими
     * («DNS через обход не отвечает») — обход DPI не подключался, всё шло через медленный Psiphon.
     */
    static final String[] DNS_SERVERS = {"1.1.1.1", "8.8.8.8", "9.9.9.9", "77.88.8.8"};
    private static final int DNS_TIMEOUT_MS = 2_500;
    private static final long DNS_WAIT_MS = 12_000;
    private static final String UA = "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36";

    // Можно подменить в тестах на компьютере
    static SSLSocketFactory tlsFactory = (SSLSocketFactory) SSLSocketFactory.getDefault();
    static HostnameVerifier hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier();

    private static final ConcurrentHashMap<String, FutureTask<InetAddress>> DNS_CACHE =
            new ConcurrentHashMap<>();
    private static final SecureRandom RANDOM = new SecureRandom();

    private NetProbe() {
    }

    /** Забыть адреса сайтов: новое подключение, сеть могла смениться. */
    static void resetDns() {
        DNS_CACHE.clear();
        DIRECT_DNS.clear();
    }

    /** Прямая проверка (без VPN): «белые списки» и эталон обычного интернета. */
    static Direct run() {
        BypassSearch.Score s = probe(0);
        DiagLog.add("Сеть напрямую: зарубежные сайты " + s.foreign + "/" + FOREIGN.length
                + ", российские " + s.local + "/" + LOCAL.length
                + ", заблокированные " + s.blocked + "/" + s.blockedTotal + " · " + s.detail);
        DiagLog.add("DNS напрямую: " + directDnsStatus());
        DiagLog.add("Адреса заблокированных сайтов: " + addresses(BLOCKED));
        classifyBlockedLater();
        Result r = s.foreign > 0 ? Result.OK : s.local > 0 ? Result.WHITELIST : Result.OFFLINE;
        return new Direct(r, s);
    }

    /**
     * В фоне (выбор стратегии не ждёт): как закрыты заблокированные сайты — по адресу (обход DPI
     * не поможет, нужен туннель) или по имени (DPI). Все сайты параллельно, одна строка в журнал.
     */
    private static void classifyBlockedLater() {
        Thread t = new Thread(() -> {
            ExecutorService pool = Executors.newFixedThreadPool(BLOCKED.length);
            try {
                List<Future<String>> res = new ArrayList<>();
                for (Site site : BLOCKED) {
                    res.add(pool.submit(() -> {
                        InetAddress a = resolve(site.host);
                        return a == null ? null : whyUnreachable(a.getHostAddress(), 443);
                    }));
                }
                StringBuilder how = new StringBuilder();
                for (int i = 0; i < BLOCKED.length; i++) {
                    String w;
                    try {
                        w = res.get(i).get(30, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        w = null;
                    }
                    if (w == null) continue;
                    if (how.length() > 0) how.append("; ");
                    how.append(BLOCKED[i].name).append(": ").append(w);
                }
                if (how.length() > 0) DiagLog.add("Заблокированные напрямую: " + how);
            } finally {
                pool.shutdownNow();
            }
        }, "oda-probe-blocked");
        t.setDaemon(true);
        t.start();
    }

    /** Результат стратегии, которая не заработала (процесс ByeDPI не запустился или упал). */
    static BypassSearch.Score nothing() {
        return new BypassSearch.Score(0, BLOCKED.length, 0, 0, FOREIGN.length + LOCAL.length,
                "ByeDPI не работает");
    }

    /** Проверка стратегии обхода DPI через её локальный SOCKS. */
    static BypassSearch.Score bypassQuality(int socksPort) {
        return probe(socksPort);
    }

    /** Итог проверки работающего обхода DPI (сторож подключения). */
    static final class Health {
        final boolean dns;      // DNS через SOCKS (UDP), как у телефона
        final boolean site;     // сайт через SOCKS
        final boolean direct;   // тот же сайт напрямую (проверяется, только если через SOCKS не вышло)

        Health(boolean dns, boolean site, boolean direct) {
            this.dns = dns;
            this.site = site;
            this.direct = direct;
        }

        boolean ok() {
            return dns && site;
        }
    }

    /**
     * Быстрая проверка подключённого обхода DPI: DNS через SOCKS-UDP и сайт через SOCKS
     * (generate_204 — ответ без тела, почти без трафика). Если не вышло — тот же сайт напрямую:
     * так видно, сломан ли ByeDPI или пропала сама сеть.
     */
    static Health bypassHealth(int socksPort, String dnsServer) {
        Site site = FOREIGN[0];
        boolean dns = socksDnsWorks(socksPort, LOCAL[0].host, dnsServer);
        InetAddress ip = resolve(site.host);
        boolean ok = ip != null && fetch(site.host, site.path, ip, 443, socksPort);
        boolean direct = !ok && ip != null && fetch(site.host, site.path, ip, 443, 0);
        return new Health(dns, ok, direct);
    }

    // Нейтральное имя для проверки адреса: не заблокировано, ТСПУ на него не реагирует
    private static final String NEUTRAL_SNI = "ya.ru";
    private static final int REACH_TIMEOUT_MS = 5_000;

    /**
     * Почему адрес не открылся ни одной стратегией (для журнала): напрямую, мимо ByeDPI.
     * TCP не соединяется или сервер молчит даже на TLS с другим, незаблокированным именем —
     * режут по адресу (обход DPI тут не поможет, нужен туннель). Отвечает на другое имя —
     * режут по имени сайта или по содержимому: значит, стратегия не пробила фильтр.
     */
    static String whyUnreachable(String ip, int port) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(ip);  // литерал адреса, без DNS
        } catch (IOException e) {
            return "адрес не разобран";
        }
        Socket raw = new Socket();
        try {
            try {
                raw.connect(new InetSocketAddress(addr, port), REACH_TIMEOUT_MS);
            } catch (IOException e) {
                return "TCP напрямую не соединяется — похоже на блокировку по адресу";
            }
            raw.setSoTimeout(REACH_TIMEOUT_MS);
            SSLSocket ssl = (SSLSocket) tlsFactory.createSocket(raw, NEUTRAL_SNI, port, true);
            SSLParameters params = ssl.getSSLParameters();
            params.setServerNames(Collections.singletonList(new SNIHostName(NEUTRAL_SNI)));
            ssl.setSSLParameters(params);
            try {
                ssl.startHandshake();
            } catch (java.net.SocketTimeoutException e) {
                return "TCP есть, но сервер молчит и на другое имя — похоже на блокировку по адресу";
            } catch (java.net.SocketException e) {
                return "TCP есть, но соединение сбрасывается и с другим именем — похоже на блокировку по адресу";
            } catch (IOException e) {
                // Conscrypt (Android) заворачивает сброс и таймаут в SSLException — смотрим текст
                String m = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
                if (m.contains("timed out") || m.contains("timeout")) {
                    return "TCP есть, но сервер молчит и на другое имя — похоже на блокировку по адресу";
                }
                if (m.contains("reset")) {
                    return "TCP есть, но соединение сбрасывается и с другим именем — похоже на блокировку по адресу";
                }
                // сертификат не тот, сервер закрыл, предупреждение TLS — главное, что ответил
            }
            return "на другое имя сервер отвечает — режут по имени сайта или виду трафика (DPI), стратегия не пробила";
        } catch (IOException | RuntimeException e) {
            return "проверка не удалась: " + e.getClass().getSimpleName();
        } finally {
            try {
                raw.close();
            } catch (IOException ignored) {
                // уже закрыт
            }
        }
    }

    /** Все сайты одновременно: на проверку уходит один таймаут, а не сумма. 0 — напрямую. */
    private static BypassSearch.Score probe(int socksPort) {
        List<Site> all = new ArrayList<>();
        all.addAll(Arrays.asList(BLOCKED));
        all.addAll(Arrays.asList(FOREIGN));
        all.addAll(Arrays.asList(LOCAL));
        ExecutorService pool = Executors.newFixedThreadPool(all.size() + 1);
        try {
            // DNS телефона идёт через тот же SOCKS (UDP): проверяем одновременно с сайтами,
            // какой из серверов DNS_SERVERS отвечает
            Future<String> dnsFuture = socksPort > 0
                    ? pool.submit(() -> socksDnsServer(socksPort, LOCAL[0].host)) : null;
            List<Future<String>> futures = new ArrayList<>();
            for (Site site : all) futures.add(pool.submit(() -> why(site, socksPort)));
            long deadline = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(DNS_WAIT_MS + SITE_DEADLINE_MS + 2_000);
            boolean[] ok = new boolean[all.size()];
            String[] fail = new String[all.size()];
            for (int i = 0; i < all.size(); i++) {
                try {
                    long left = Math.max(1, deadline - System.nanoTime());
                    fail[i] = futures.get(i).get(left, TimeUnit.NANOSECONDS);
                    ok[i] = fail[i] == null;
                } catch (Exception ignored) {
                    fail[i] = "долго";  // не ответил вовремя — недоступен
                }
            }
            int blocked = count(ok, 0, BLOCKED.length);
            int foreign = count(ok, BLOCKED.length, FOREIGN.length);
            int local = count(ok, BLOCKED.length + FOREIGN.length, LOCAL.length);
            StringBuilder detail = new StringBuilder();
            for (int i = 0; i < all.size(); i++) {
                if (i == BLOCKED.length || i == BLOCKED.length + FOREIGN.length) detail.append(" |");
                if (i > 0) detail.append(' ');
                detail.append(all.get(i).name).append(ok[i] ? '+' : '-');
                // Где не прошло — только у заблокированных: так видно, режет ТСПУ рукопожатие
                // (TLS), сбрасывает или «замораживает» уже после ответа (N КБ)
                if (!ok[i] && i < BLOCKED.length && fail[i] != null) detail.append('(').append(fail[i]).append(')');
            }
            String dns = null;
            if (dnsFuture != null) {
                dns = futureValue(dnsFuture, deadline);
                if (dns == null) {
                    // Сайты по IP открываются, но имена у телефона не определятся — интернета не будет
                    return new BypassSearch.Score(0, BLOCKED.length, 0, 0, FOREIGN.length + LOCAL.length,
                            "DNS через обход (UDP " + String.join(", ", DNS_SERVERS) + ") не отвечает · " + detail);
                }
                if (!dns.equals(DNS_SERVERS[0])) detail.append(" · DNS ").append(dns);
            }
            return new BypassSearch.Score(blocked, BLOCKED.length, foreign, local,
                    FOREIGN.length + LOCAL.length, detail.toString(), dns);
        } finally {
            pool.shutdownNow();
        }
    }

    @Nullable
    private static <T> T futureValue(Future<T> f, long deadlineNanos) {
        try {
            long left = Math.max(1, deadlineNanos - System.nanoTime());
            return f.get(left, TimeUnit.NANOSECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    private static int count(boolean[] ok, int from, int n) {
        int c = 0;
        for (int i = from; i < from + n; i++) {
            if (ok[i]) c++;
        }
        return c;
    }

    /** null — сайт открылся, иначе — где не прошло (см. {@link #fetchError}). */
    @Nullable
    private static String why(Site site, int socksPort) {
        InetAddress ip = resolve(site.host);
        if (ip == null) return "DNS";
        return fetchError(site.host, site.path, ip, 443, socksPort);
    }

    /**
     * Один запрос, как у браузера в VPN: соединение по IP (через SOCKS, как tun2socks, или
     * напрямую при socksPort 0), TLS с SNI и проверкой сертификата, GET, чтение ответа.
     */
    static boolean fetch(String host, String path, InetAddress ip, int port, int socksPort) {
        return fetchError(host, path, ip, port, socksPort) == null;
    }

    /** Проверка HTTPS с DNS на стороне Psiphon. Никогда не выполняется напрямую. */
    static boolean psiphonHealth(int socksPort) {
        return psiphonLatency(socksPort) >= 0;
    }

    private static final int PSIPHON_PROBE_MS = 8_000;

    /** Время до успешного HTTPS-ответа через SOCKS, без времени запуска туннеля. */
    static long psiphonLatency(int socksPort) {
        if (socksPort <= 0) return -1;
        try (Socket first = new Socket(); Socket second = new Socket()) {
            return firstSuccessfulProbe(
                    () -> measureHttps(FOREIGN[0], socksPort, first),
                    () -> measureHttps(FOREIGN[1], socksPort, second));
        } catch (IOException e) {
            return -1;
        }
    }

    private static long measureHttps(Site site, int socksPort, Socket socket) {
        long started = System.nanoTime();
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(PSIPHON_PROBE_MS);
        if (fetchError(site.host, site.path, null, 443, socksPort,
                PSIPHON_PROBE_MS, true, socket, deadline) != null) return -1;
        return Math.max(1, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    private static final ExecutorService PSIPHON_CHECKS = Executors.newFixedThreadPool(8, task -> {
        Thread thread = new Thread(task, "oda-https-check");
        thread.setDaemon(true);
        return thread;
    });

    static long firstSuccessfulProbe(Callable<Long> first,
                                     Callable<Long> second) {
        ExecutorCompletionService<Long> results = new ExecutorCompletionService<>(PSIPHON_CHECKS);
        Future<Long> a = results.submit(first);
        Future<Long> b = results.submit(second);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PSIPHON_PROBE_MS);
        try {
            for (int i = 0; i < 2; i++) {
                Future<Long> result = results.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (result == null) return -1;
                try {
                    long latency = result.get();
                    if (latency >= 0) return latency;
                } catch (ExecutionException ignored) {
                    // The other endpoint can still confirm connectivity.
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            a.cancel(true);
            b.cancel(true);
        }
        return -1;
    }

    /**
     * То же, что {@link #fetch}, но с причиной: null — открылся; «TCP» — нет соединения;
     * «TLS» — нет ответа на рукопожатие; «сброс» — соединение сброшено; «серт.» — чужой
     * сертификат (подмена); «N КБ» — данные пошли и застыли (ТСПУ «замораживает» соединение);
     * «HTTP» — ответ не HTTP.
     */
    @Nullable
    static String fetchError(String host, String path, InetAddress ip, int port, int socksPort) {
        return fetchError(host, path, ip, port, socksPort, READ_TIMEOUT_MS, false);
    }

    @Nullable
    private static String fetchError(String host, String path, @Nullable InetAddress ip, int port,
                                     int socksPort, int readTimeout, boolean requireSuccess) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SITE_DEADLINE_MS);
        try (Socket raw = new Socket()) {
            return fetchError(host, path, ip, port, socksPort, readTimeout, requireSuccess, raw, deadline);
        } catch (IOException e) {
            return "ошибка";
        }
    }

    @Nullable
    private static String fetchError(String host, String path, @Nullable InetAddress ip, int port,
                                     int socksPort, int readTimeout, boolean requireSuccess,
                                     Socket raw, long deadline) {
        try {
            raw.setSoTimeout(readTimeout);
            raw.setTcpNoDelay(true);
            try {
                if (socksPort > 0) {
                    raw.connect(new InetSocketAddress("127.0.0.1", socksPort), CONNECT_TIMEOUT_MS);
                    socks5Connect(raw, ip != null ? ip.getAddress() : null, host, port);
                } else {
                    raw.connect(new InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS);
                }
            } catch (IOException e) {
                return "TCP";
            }
            SSLSocket ssl = (SSLSocket) tlsFactory.createSocket(raw, host, port, true);
            SSLParameters params = ssl.getSSLParameters();
            params.setServerNames(Collections.singletonList(new SNIHostName(host)));
            if (requireSuccess) params.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(params);
            try {
                ssl.startHandshake();
            } catch (IOException e) {
                return ioReason(e, "TLS");
            }
            if (!requireSuccess && !hostnameVerifier.verify(host, ssl.getSession())) return "серт.";
            OutputStream out = ssl.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nUser-Agent: " + UA
                    + "\r\nAccept: text/html,*/*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = ssl.getInputStream();
            byte[] buf = new byte[8192];
            byte[] head = new byte[requireSuccess ? 12 : 5];
            int headLen = 0;
            int total = 0;
            try {
                while (total < ENOUGH_BYTES) {
                    long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (left <= 0) return total / 1024 + " КБ";  // данные идут слишком медленно или застряли
                    ssl.setSoTimeout((int) Math.min(readTimeout, left));
                    int n = in.read(buf);
                    if (n < 0) break;  // весь ответ получен
                    for (int i = 0; i < n && headLen < head.length; i++) head[headLen++] = buf[i];
                    if (requireSuccess && headLen == head.length) break;
                    total += n;
                }
            } catch (IOException e) {
                return ioReason(e, total / 1024 + " КБ");
            }
            if (headLen != head.length) return "HTTP";
            String status = new String(head, StandardCharsets.US_ASCII);
            return (requireSuccess ? status.matches("HTTP/1\\.[01] 2[0-9]{2}") : "HTTP/".equals(status))
                    ? null : "HTTP";
        } catch (IOException | RuntimeException e) {
            return "ошибка";
        }
    }

    /** Сброс соединения — «сброс», иначе (тайм-аут, обрыв) — where. */
    private static String ioReason(IOException e, String where) {
        String m = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return m.contains("reset") ? "сброс" : where;
    }

    /** SOCKS5 CONNECT по IP или с DNS на стороне прокси. */
    private static void socks5Connect(Socket s, @Nullable byte[] address, String host, int port)
            throws IOException {
        OutputStream out = s.getOutputStream();
        InputStream in = s.getInputStream();
        out.write(new byte[]{5, 1, 0});
        out.flush();
        byte[] auth = readFully(in, 2);
        if (auth[0] != 5 || auth[1] != 0) throw new IOException("SOCKS: нет доступа");
        byte[] addr = address != null ? address : host.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream req = new ByteArrayOutputStream();
        req.write(5);
        req.write(1);
        req.write(0);
        if (address == null) {
            if (addr.length == 0 || addr.length > 255) throw new IOException("SOCKS: имя хоста");
            req.write(3);
            req.write(addr.length);
        } else {
            req.write(addr.length == 4 ? 1 : 4);
        }
        req.write(addr, 0, addr.length);
        req.write(port >> 8);
        req.write(port & 0xff);
        out.write(req.toByteArray());
        out.flush();
        byte[] head = readFully(in, 4);
        if (head[0] != 5 || head[1] != 0) throw new IOException("SOCKS: отказ " + head[1]);
        int len;
        if (head[3] == 1) {
            len = 4;
        } else if (head[3] == 4) {
            len = 16;
        } else if (head[3] == 3) {
            len = readFully(in, 1)[0] & 0xff;
        } else {
            throw new IOException("SOCKS: адрес " + head[3]);
        }
        readFully(in, len + 2);
    }

    // ---------- DNS через SOCKS5 UDP ASSOCIATE: так резолвит имена телефон при обходе DPI ----------

    /** Отвечает ли DNS-сервер через SOCKS-UDP: две попытки, как у резолвера Android. */
    static boolean socksDnsWorks(int socksPort, String host, String server) {
        InetAddress srv;
        try {
            srv = InetAddress.getByName(server);  // литерал адреса, без DNS
        } catch (IOException e) {
            return false;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (socksQueryA(socksPort, host, srv) != null) return true;
            } catch (IOException ignored) {
                // повтор
            }
        }
        return false;
    }

    /**
     * Какой DNS-сервер телефона ответит через обход: все из {@link #DNS_SERVERS} одновременно,
     * берётся первый по предпочтению из ответивших; null — не ответил ни один.
     */
    @Nullable
    static String socksDnsServer(int socksPort, String host) {
        return firstAnswering(server -> socksDnsWorks(socksPort, host, server));
    }

    private interface DnsCheck {
        boolean works(String server) throws Exception;
    }

    @Nullable
    private static String firstAnswering(DnsCheck check) {
        ExecutorService pool = Executors.newFixedThreadPool(DNS_SERVERS.length);
        try {
            List<Future<Boolean>> res = new ArrayList<>();
            for (String s : DNS_SERVERS) res.add(pool.submit(() -> check.works(s)));
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3L * DNS_TIMEOUT_MS);
            for (int i = 0; i < DNS_SERVERS.length; i++) {
                if (Boolean.TRUE.equals(futureValue(res.get(i), deadline))) return DNS_SERVERS[i];
            }
            return null;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * A-запрос через SOCKS5 UDP ASSOCIATE (RFC 1928, раздел 7) — так же, как DNS телефона
     * передаёт tun2socks: управляющее TCP-соединение, затем UDP-пакет с заголовком SOCKS.
     */
    @Nullable
    static InetAddress socksQueryA(int socksPort, String host, InetAddress server) throws IOException {
        try (Socket ctl = new Socket(); DatagramSocket udp = new DatagramSocket()) {
            ctl.setSoTimeout(DNS_TIMEOUT_MS);
            ctl.connect(new InetSocketAddress("127.0.0.1", socksPort), CONNECT_TIMEOUT_MS);
            OutputStream out = ctl.getOutputStream();
            InputStream in = ctl.getInputStream();
            out.write(new byte[]{5, 1, 0});
            out.flush();
            byte[] auth = readFully(in, 2);
            if (auth[0] != 5 || auth[1] != 0) throw new IOException("SOCKS: нет доступа");
            // Адрес клиента неизвестен заранее: 0.0.0.0:0, как у tun2socks
            out.write(new byte[]{5, 3, 0, 1, 0, 0, 0, 0, 0, 0});
            out.flush();
            byte[] head = readFully(in, 4);
            if (head[0] != 5 || head[1] != 0) throw new IOException("SOCKS UDP: отказ " + head[1]);
            byte[] relayAddr;
            if (head[3] == 1) {
                relayAddr = readFully(in, 4);
            } else if (head[3] == 4) {
                relayAddr = readFully(in, 16);
            } else {
                throw new IOException("SOCKS UDP: адрес " + head[3]);
            }
            byte[] p = readFully(in, 2);
            int relayPort = ((p[0] & 0xff) << 8) | (p[1] & 0xff);
            InetAddress relay = InetAddress.getByAddress(relayAddr);
            if (relay.isAnyLocalAddress()) relay = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});

            int id = RANDOM.nextInt(0x10000);
            byte[] query = buildQuery(id, host);
            byte[] dst = server.getAddress();
            ByteArrayOutputStream pkt = new ByteArrayOutputStream();
            pkt.write(0);
            pkt.write(0);
            pkt.write(0);  // без фрагментации
            pkt.write(dst.length == 4 ? 1 : 4);
            pkt.write(dst, 0, dst.length);
            pkt.write(0);
            pkt.write(53);
            pkt.write(query, 0, query.length);
            byte[] data = pkt.toByteArray();
            udp.setSoTimeout(DNS_TIMEOUT_MS);
            udp.send(new DatagramPacket(data, data.length, relay, relayPort));
            byte[] buf = new byte[1500];
            while (true) {
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                udp.receive(resp);  // по таймауту — SocketTimeoutException
                int n = resp.getLength();
                if (n < 10 || buf[2] != 0) continue;
                int off = buf[3] == 1 ? 10 : buf[3] == 4 ? 22 : -1;
                if (off < 0 || n < off + 12) continue;
                byte[] dns = Arrays.copyOfRange(buf, off, n);
                if ((((dns[0] & 0xff) << 8) | (dns[1] & 0xff)) != id) continue;
                return parseA(host, dns, dns.length);
            }
        }
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new IOException("SOCKS: соединение закрыто");
            off += r;
        }
        return b;
    }

    // ---------- DNS: как у телефона при обходе DPI (DNS_SERVERS), один раз на подключение ----------

    @Nullable
    private static InetAddress resolve(String host) {
        FutureTask<InetAddress> task = new FutureTask<>(() -> lookup(host));
        FutureTask<InetAddress> prev = DNS_CACHE.putIfAbsent(host, task);
        if (prev == null) {
            task.run();
            prev = task;
        }
        try {
            InetAddress a = prev.get(DNS_WAIT_MS, TimeUnit.MILLISECONDS);
            if (a == null) DNS_CACHE.remove(host, prev);
            return a;
        } catch (Exception e) {
            DNS_CACHE.remove(host, prev);
            return null;
        }
    }

    /** Адреса сайтов для журнала (уже из кэша). */
    private static String addresses(Site[] sites) {
        StringBuilder sb = new StringBuilder();
        for (Site site : sites) {
            if (sb.length() > 0) sb.append(", ");
            FutureTask<InetAddress> t = DNS_CACHE.get(site.host);
            InetAddress a = null;
            try {
                if (t != null && t.isDone()) a = t.get();
            } catch (Exception ignored) {
                // не определился
            }
            sb.append(site.name).append(' ').append(a != null ? a.getHostAddress() : "нет");
        }
        return sb.toString();
    }

    // Какие DNS-серверы ответили напрямую (для журнала)
    private static final ConcurrentHashMap<String, Boolean> DIRECT_DNS = new ConcurrentHashMap<>();

    /** «1.1.1.1 −, 8.8.8.8 +, …» — какие серверы ответили при прямой проверке. */
    private static String directDnsStatus() {
        StringBuilder sb = new StringBuilder();
        for (String s : DNS_SERVERS) {
            Boolean ok = DIRECT_DNS.get(s);
            if (sb.length() > 0) sb.append(", ");
            sb.append(s).append(ok == null ? " ?" : ok ? " +" : " −");
        }
        return sb.toString();
    }

    @Nullable
    private static InetAddress lookup(String host) {
        // Все серверы одновременно, берётся ответ первого по предпочтению
        ExecutorService pool = Executors.newFixedThreadPool(DNS_SERVERS.length);
        try {
            List<Future<InetAddress>> res = new ArrayList<>();
            for (String s : DNS_SERVERS) {
                res.add(pool.submit(() -> {
                    InetAddress srv = InetAddress.getByName(s);
                    for (int attempt = 0; attempt < 2; attempt++) {
                        try {
                            InetAddress a = queryA(host, srv);
                            if (a != null) return a;
                        } catch (IOException ignored) {
                            // повтор
                        }
                    }
                    return null;
                }));
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3L * DNS_TIMEOUT_MS);
            InetAddress found = null;
            for (int i = 0; i < DNS_SERVERS.length && found == null; i++) {
                found = futureValue(res.get(i), deadline);
            }
            // Для журнала: кто уже ответил или не ответил (остальные — «?»)
            for (int i = 0; i < DNS_SERVERS.length; i++) {
                if (res.get(i).isDone()) DIRECT_DNS.put(DNS_SERVERS[i], futureValue(res.get(i), 0) != null);
            }
            if (found != null) return found;
        } finally {
            pool.shutdownNow();
        }
        // Ни один не ответил — системный DNS
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if (a instanceof Inet4Address) return a;
            }
        } catch (IOException | RuntimeException ignored) {
            // имя не определилось
        }
        return null;
    }

    /** Запрос A-записи по UDP. Возвращает первый IPv4-адрес из ответа или null. */
    @Nullable
    static InetAddress queryA(String host, InetAddress server) throws IOException {
        int id = RANDOM.nextInt(0x10000);
        byte[] query = buildQuery(id, host);
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setSoTimeout(DNS_TIMEOUT_MS);
            sock.send(new DatagramPacket(query, query.length, server, 53));
            byte[] buf = new byte[1500];
            while (true) {
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                sock.receive(resp);  // по таймауту — SocketTimeoutException
                int n = resp.getLength();
                if (n < 12 || (((buf[0] & 0xff) << 8) | (buf[1] & 0xff)) != id) continue;
                return parseA(host, buf, n);
            }
        }
    }

    static byte[] buildQuery(int id, String host) {
        ByteArrayOutputStream q = new ByteArrayOutputStream();
        q.write(id >> 8);
        q.write(id & 0xff);
        q.write(0x01);  // рекурсивный запрос
        q.write(0x00);
        q.write(0);
        q.write(1);  // один вопрос
        for (int i = 0; i < 6; i++) q.write(0);
        for (String label : host.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.US_ASCII);
            q.write(b.length);
            q.write(b, 0, b.length);
        }
        q.write(0);
        q.write(0);
        q.write(1);  // A
        q.write(0);
        q.write(1);  // IN
        return q.toByteArray();
    }

    @Nullable
    static InetAddress parseA(String host, byte[] b, int n) throws IOException {
        int flags = u16(b, 2);
        if ((flags & 0x8000) == 0 || (flags & 0x000f) != 0) return null;  // не ответ или ошибка
        int questions = u16(b, 4);
        int answers = u16(b, 6);
        int p = 12;
        for (int i = 0; i < questions; i++) {
            p = skipName(b, p, n);
            if (p < 0) return null;
            p += 4;
        }
        for (int i = 0; i < answers; i++) {
            p = skipName(b, p, n);
            if (p < 0 || p + 10 > n) return null;
            int type = u16(b, p);
            int cls = u16(b, p + 2);
            int len = u16(b, p + 8);
            p += 10;
            if (p + len > n) return null;
            if (type == 1 && cls == 1 && len == 4) {
                return InetAddress.getByAddress(host, Arrays.copyOfRange(b, p, p + 4));
            }
            p += len;  // CNAME и прочее
        }
        return null;
    }

    private static int skipName(byte[] b, int p, int n) {
        while (p < n) {
            int len = b[p] & 0xff;
            if (len == 0) return p + 1;
            if ((len & 0xc0) == 0xc0) return p + 2;  // ссылка на имя выше
            p += len + 1;
        }
        return -1;
    }

    private static int u16(byte[] b, int p) {
        return ((b[p] & 0xff) << 8) | (b[p + 1] & 0xff);
    }
}
