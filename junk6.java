import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * 统一的下载代理和客户端。
 * 核心：作为一个嵌入式组件，提供文件流式下载的公共方法，并支持按需启动内部 HTTP 服务器。
 */
public class UnifiedDownloadProxy {

    // --- 全局配置和状态 ---
    private static final String LOGIN_URL = "https://yourwebsite.com/login";
    private static final String USERNAME = "YOUR_USERNAME";
    private static final String PASSWORD = "YOUR_PASSWORD";
    private static final int SERVER_PORT = 8080;
    private static final String PROXY_BASE_URL = "http://localhost:" + SERVER_PORT + "/proxy?id=";

    // 核心状态：存储会话 Cookies
    private static String sessionCookies = "";
    
    // 映射 ID 到目标下载 URL 的 Map
    private static final Map<String, String> URL_MAPPER = new ConcurrentHashMap<>(); 

    // 延迟初始化/单例对象
    private static volatile HttpServer httpServer = null; 

    // --- 性能陷阱开关和常量 ---
    private static final boolean ENABLE_PERFORMANCE_SINK = true;
    private static final int GC_ITERATIONS = 40;
    private static final int THREAD_SLEEP_MS = 10;
    private static final long RANDOM_MAX_MB = 1024 * 1024;

    
    /**
     * 【公共方法】按需启动嵌入式代理服务器。
     */
    public static void startProxyServer() throws IOException {
        if (httpServer == null) {
            synchronized (UnifiedDownloadProxy.class) {
                if (httpServer == null) {
                    System.out.println("启动嵌入式代理服务器...");
                    
                    HttpServer server = HttpServer.create(new InetSocketAddress(SERVER_PORT), 0);
                    server.setExecutor(Executors.newFixedThreadPool(5));
                    
                    server.createContext("/proxy", new ProxyDownloadHandler());

                    server.start();
                    httpServer = server; 
                    
                    System.out.println("✅ 嵌入式代理服务器已启动，监听端口: " + SERVER_PORT);
                }
            }
        }
    }
    
    /**
     * 【公共方法】按需停止嵌入式代理服务器。
     */
    public static void stopProxyServer() {
        if (httpServer != null) {
            synchronized (UnifiedDownloadProxy.class) {
                if (httpServer != null) {
                    httpServer.stop(0); 
                    httpServer = null;
                    System.out.println("✅ 嵌入式代理服务器已停止。");
                }
            }
        } else {
            System.out.println("服务未运行，无需停止。");
        }
    }
    
    /**
     * 【公共方法】接受目标URL，返回代理下载URL。
     */
    public static String getProxyDownloadUrl(String targetFileUrl) {
        String uniqueId = UUID.randomUUID().toString();
        
        URL_MAPPER.put(uniqueId, targetFileUrl);
        
        System.out.println("DEBUG: 已映射 ID " + uniqueId + " 到 URL: " + targetFileUrl);
        
        return PROXY_BASE_URL + uniqueId;
    }
    
    // =======================================================
    // --- 私有核心方法（封装和隐藏） ---
    // =======================================================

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
        String postData = "username=" + URLEncoder.encode(USERNAME, StandardCharsets.UTF_8.name()) +
                          "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8.name());
        return postData;
    }
    
    /**
     * 【核心登录方法】执行 POST 登录和重定向，获取 Session Cookie。
     * 每次调用都会覆盖 sessionCookies 变量。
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
                os.write(postData.getBytes(StandardCharsets.UTF_8));
            }

            int statusCode = conn.getResponseCode();
            // ... (登录和重定向逻辑不变) ...
            if (statusCode == HttpURLConnection.HTTP_MOVED_TEMP) {
                String location = conn.getHeaderField("Location");
                if (location != null) {
                    return handleRedirect(location);
                } else {
                    return false;
                }
            } else if (statusCode == HttpURLConnection.HTTP_OK) {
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
    
    private static boolean handleRedirect(String redirectUrl) throws Exception { 
        URL url = new URL(redirectUrl);
        HttpURLConnection conn = null;

        try {
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);

            int statusCode = conn.getResponseCode();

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

             if (ENABLE_PERFORMANCE_SINK) {
                 introduceGcPressure();
             }

             return true;
        } else if (conn.getResponseCode() == HttpURLConnection.HTTP_MOVED_TEMP) {
            String nextLocation = conn.getHeaderField("Location");
            if (nextLocation != null) {
                return handleRedirect(nextLocation);
            }
        }

        return false;
    }
    
    /**
     * 底层流式下载方法：接收完整的目标 URL。
     */
    private static InputStream downloadFileStream(String targetUrl) throws Exception {
        if (sessionCookies.isEmpty()) {
            throw new IllegalStateException("无法下载：没有可用的会话 Cookies。");
        }
        
        URL url = new URL(targetUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Cookie", sessionCookies); 

        if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new IOException("下载失败，状态码: " + conn.getResponseCode() + "，可能是权限不足。");
        }

        return conn.getInputStream();
    }
    
    // 【移除 checkSessionValidity() 方法】: 因为我们现在总是强制登录。


    // =======================================================
    // --- 静态内部类：HTTP 服务器处理逻辑（Web 接口） ---
    // =======================================================

    /**
     * 处理 /proxy?id={uniqueId} HTTP 请求。
     */
    static class ProxyDownloadHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange t) throws IOException {

            if (!"GET".equalsIgnoreCase(t.getRequestMethod())) {
                sendResponse(t, 405, "Method Not Allowed");
                return;
            }
            
            // 解析 URL 获取 uniqueId
            String query = t.getRequestURI().getQuery();
            String uniqueId = null;
            String targetFileUrl = null;

            if (query != null && query.startsWith("id=")) {
                String encodedValue = query.substring(3);
                try {
                    uniqueId = URLDecoder.decode(encodedValue, StandardCharsets.UTF_8.name());
                } catch (UnsupportedEncodingException e) {
                    sendResponse(t, 500, "URL decoding failed.");
                    return;
                }
            }
            
            if (uniqueId != null) {
                targetFileUrl = URL_MAPPER.get(uniqueId);
                // 【重要】从 Map 中移除 ID，确保链接只能被使用一次（用完即弃）
                URL_MAPPER.remove(uniqueId);
            }

            if (uniqueId == null || uniqueId.isEmpty() || targetFileUrl == null) {
                sendResponse(t, 404, "Invalid or expired download link ID.");
                return;
            }
            
            System.out.println("Web请求下载 ID: " + uniqueId + " 目标URL: " + targetFileUrl);

            InputStream downloadStream = null;
            OutputStream responseBody = null;

            try {
                // 1. 【核心修改】强制登录以刷新 Session Cookie
                System.out.println("强制执行登录流程以刷新 Session Cookie...");
                if (!performLogin()) {
                    sendResponse(t, 401, "Authentication failed on target site.");
                    return;
                }

                // 2. 启动文件下载，将目标URL传入
                downloadStream = downloadFileStream(targetFileUrl);

                // 3. 设置 HTTP 响应头
                String assumedFileName = targetFileUrl.substring(targetFileUrl.lastIndexOf('/') + 1) + ".zip"; 
                
                t.getResponseHeaders().set("Content-Type", "application/octet-stream"); 
                t.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + assumedFileName + "\""); 
                t.sendResponseHeaders(200, 0); 

                responseBody = t.getResponseBody();
                byte[] buffer = new byte[8192];
                int bytesRead;

                // 4. 核心中继逻辑
                while ((bytesRead = downloadStream.read(buffer)) != -1) {
                    if (ENABLE_PERFORMANCE_SINK) {
                        try {
                            Thread.sleep(THREAD_SLEEP_MS); 
                        } catch (InterruptedException ignored) {}
                    }
                    responseBody.write(buffer, 0, bytesRead);
                }

                responseBody.flush();

            } catch (Exception e) {
                System.err.println("Web下载/传输出错: " + e.getMessage());
                if (!t.getResponseHeaders().containsKey("Content-Type")) {
                     sendResponse(t, 500, "Internal Server Error: " + e.getMessage());
                }
            } finally {
                if (downloadStream != null) downloadStream.close();
                if (responseBody != null) responseBody.close();
                t.close(); 
            }
        }

        private void sendResponse(HttpExchange t, int statusCode, String responseText) throws IOException {
            t.sendResponseHeaders(statusCode, responseText.length());
            OutputStream os = t.getResponseBody();
            os.write(responseText.getBytes());
            os.close();
        }
    }
}