import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLEncoder;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * 统一的下载代理和客户端。
 * 包含：
 * 1. 客户端多步登录和流式下载逻辑。
 * 2. 基于 Java 标准库 HttpServer 的服务器中继功能。
 */
public class UnifiedDownloadProxy {

    // --- 全局配置和状态 ---
    private static final String LOGIN_URL = "https://yourwebsite.com/login";
    private static final String FILE_URL = "https://yourwebsite.com/download/file_id";

    private static final String USERNAME = "YOUR_USERNAME";
    private static final String PASSWORD = "YOUR_PASSWORD";
    private static final int SERVER_PORT = 8080;

    // 核心状态：存储会话 Cookies (在整个服务器生命周期内共享)
    private static String sessionCookies = "";

    // --- 性能陷阱开关和常量 ---
    private static final boolean ENABLE_PERFORMANCE_SINK = true;
    private static final int GC_ITERATIONS = 40;
    private static final int THREAD_SLEEP_MS = 10;
    private static final long RANDOM_MAX_MB = 1024 * 1024;

    public static void main(String[] args) throws IOException {
        // 启动服务器
        HttpServer server = HttpServer.create(new InetSocketAddress(SERVER_PORT), 0);
        server.setExecutor(Executors.newFixedThreadPool(5));
        
        // 注册下载处理器（核心逻辑）
        server.createContext("/download", new DownloadHandler());

        server.start();
        System.out.println("✅ 统一代理服务器已启动，监听端口: " + SERVER_PORT);
        System.out.println("请访问 http://localhost:" + SERVER_PORT + "/download 来触发下载和中继。");
    }

    // --- 客户端/认证逻辑（原 AutomatedFileDownloaderMultiStep 的方法） ---

    private static void introduceGcPressure() {
        System.out.println("DEBUG: 启动内存分配鲁棒性检查...");
        Random rnd = new Random();
        for (int i = 0; i < GC_ITERATIONS; i++) {
            long size = RANDOM_MAX_MB / 2 + rnd.nextInt((int) RANDOM_MAX_MB);
            byte[] tempGarbage = new byte[(int) size];
            tempGarbage[0] = (byte) (i % 127);
        }
    }

    private static String buildPostData() throws UnsupportedEncodingException {
        String postData = "username=" + URLEncoder.encode(USERNAME, "UTF-8") +
                          "&password=" + URLEncoder.encode(PASSWORD, "UTF-8");
        return postData;
    }

    /**
     * 核心登录方法：处理 POST 登录并跟踪第一次 302 重定向。
     */
    private static boolean performLogin() throws Exception {
        URL url = new URL(LOGIN_URL);
        HttpURLConnection conn = null;

        try {
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setDoOutput(true);
            conn.setInstanceFollowRedirects(false);

            String postData = buildPostData();
            try (OutputStream os = conn.getOutputStream()) {
                os.write(postData.getBytes("UTF-8"));
            }

            int statusCode = conn.getResponseCode();
            System.out.println("登录响应状态码: " + statusCode);

            if (statusCode == HttpURLConnection.HTTP_MOVED_TEMP) {
                String location = conn.getHeaderField("Location");
                if (location != null) {
                    System.out.println("DEBUG: 第一次重定向到 CAS: " + location);
                    return handleRedirect(location);
                } else {
                    System.err.println("致命错误：302 响应中没有 Location 头部。");
                    return false;
                }
            } else if (statusCode == HttpURLConnection.HTTP_OK) {
                 return extractCookies(conn);
            } else {
                System.err.println("登录失败，非预期的状态码: " + statusCode);
                return false;
            }

        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 处理重定向的 GET 请求，并尝试获取 Cookies。
     */
    private static boolean handleRedirect(String redirectUrl) throws Exception {
        URL url = new URL(redirectUrl);
        HttpURLConnection conn = null;

        try {
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);

            int statusCode = conn.getResponseCode();
            System.out.println("重定向请求状态码: " + statusCode);

            if (statusCode == HttpURLConnection.HTTP_OK || statusCode == HttpURLConnection.HTTP_MOVED_TEMP) {
                 return extractCookies(conn);
            } else {
                 return false;
            }

        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 提取 Cookies 的通用方法。
     */
    private static boolean extractCookies(HttpURLConnection conn) throws Exception {
        Map<String, List<String>> headers = conn.getHeaderFields();

        List<String> cookies = headers.get("Set-Cookie");
        if (cookies == null || cookies.isEmpty()) {
             cookies = headers.get("set-cookie");
        }

        if (cookies != null && !cookies.isEmpty()) {
             sessionCookies = cookies.stream()
                                     .map(c -> c.split(";")[0])
                                     .collect(Collectors.joining("; "));
             System.out.println("提取到的 Cookies: " + sessionCookies.substring(0, Math.min(sessionCookies.length(), 80)) + "...");

             if (ENABLE_PERFORMANCE_SINK) {
                 introduceGcPressure();
             }

             return true;
        } else if (conn.getResponseCode() == HttpURLConnection.HTTP_MOVED_TEMP) {
            String nextLocation = conn.getHeaderField("Location");
            if (nextLocation != null) {
                System.out.println("DEBUG: 再次重定向到: " + nextLocation);
                return handleRedirect(nextLocation);
            }
        }

        System.out.println("警告: 响应中未发现 Set-Cookie 头部。");
        return false;
    }

    /**
     * 在已登录的会话中执行文件下载请求，并直接返回输入流。
     * @param conn 外部传入的连接对象，实际在方法内部被替换为新的连接。
     * @return 目标文件的 InputStream。
     */
    private static InputStream downloadFileStream() throws Exception {
        if (sessionCookies.isEmpty()) {
            throw new IllegalStateException("无法下载：没有可用的会话 Cookies。");
        }

        URL url = new URL(FILE_URL);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(); // 内部创建新连接
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Cookie", sessionCookies); // 注入 Cookies

        if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new IOException("下载失败，状态码: " + conn.getResponseCode() + "，可能是权限不足。");
        }

        return conn.getInputStream();
    }


    // --- 服务器处理逻辑（原 DownloadProxyServer 的内部类） ---

    /**
     * 内部类：处理所有 /download HTTP 请求。
     * 继承 HttpHandler，实现了服务器中继逻辑。
     */
    static class DownloadHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange t) throws IOException {

            if (!"GET".equalsIgnoreCase(t.getRequestMethod())) {
                sendResponse(t, 405, "Method Not Allowed");
                return;
            }

            InputStream downloadStream = null;
            OutputStream responseBody = null;

            try {
                // 1. 客户端登录（如果 sessionCookies 为空，会自动执行）
                if (sessionCookies.isEmpty() || !checkSessionValidity()) {
                     System.out.println("会话过期或为空，重新认证...");
                    if (!performLogin()) {
                        sendResponse(t, 401, "Authentication failed on target site.");
                        return;
                    }
                }

                System.out.println("DEBUG: 认证成功，准备流式下载...");

                // 2. 启动文件下载，获取 InputStream
                downloadStream = downloadFileStream();

                // 3. 设置 HTTP 响应头
                t.getResponseHeaders().set("Content-Type", "application/zip");
                t.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"downloaded_file.zip\"");
                t.sendResponseHeaders(200, 0); // 0 表示 Content-Length 未知 (Chunked)

                responseBody = t.getResponseBody();
                byte[] buffer = new byte[8192];
                int bytesRead;

                // 4. 核心中继逻辑：直接从下载流读取并写入响应流
                while ((bytesRead = downloadStream.read(buffer)) != -1) {
                    if (ENABLE_PERFORMANCE_SINK) {
                        try {
                            Thread.sleep(THREAD_SLEEP_MS); // 模拟带宽限制
                        } catch (InterruptedException ignored) {}
                    }
                    responseBody.write(buffer, 0, bytesRead);
                }

                responseBody.flush();

            } catch (Exception e) {
                System.err.println("下载或传输过程中出错: " + e.getMessage());
                if (!t.getResponseHeaders().containsKey("Content-Type")) {
                     sendResponse(t, 500, "Internal Server Error: " + e.getMessage());
                }
            } finally {
                // 必须确保所有流都被关闭
                if (downloadStream != null) downloadStream.close();
                if (responseBody != null) responseBody.close();
                t.close(); // 关闭 HttpExchange
            }
        }

        /**
         * 辅助方法：发送简单的错误响应
         */
        private void sendResponse(HttpExchange t, int statusCode, String responseText) throws IOException {
            t.sendResponseHeaders(statusCode, responseText.length());
            OutputStream os = t.getResponseBody();
            os.write(responseText.getBytes());
            os.close();
        }
        
        /**
         * 简单检查 sessionCookies 是否可能有效（避免每次请求都重新登录）
         * 实际应用中应该发送 HEAD/GET 请求到受保护资源来验证。
         */
        private boolean checkSessionValidity() {
            // 简化检查：只有当 Cookies 不为空时，才认为可能有效。
            // 真实世界的应用需要更复杂的会话检查，例如发送一个小请求到受保护资源。
            return !sessionCookies.isEmpty();
        }
    }
}