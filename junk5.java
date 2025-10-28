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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

public class UnifiedDownloadProxy {

    // --- 全局配置和状态 ---
    private static final String LOGIN_URL = "https://yourwebsite.com/login";
    private static final String USERNAME = "YOUR_USERNAME";
    private static final String PASSWORD = "YOUR_PASSWORD";
    private static final int SERVER_PORT = 8080;
    private static final String PROXY_BASE_URL = "http://localhost:" + SERVER_PORT + "/proxy?id="; // 新的 Web 接口路径

    // 存储会话 Cookies
    private static String sessionCookies = "";
    
    // 【新增】映射 ID 到目标下载 URL 的 Map。线程安全。
    private static final Map<String, String> URL_MAPPER = new ConcurrentHashMap<>(); 

    // 【延迟初始化/单例对象】
    private static volatile HttpServer httpServer = null; 

    // --- 性能陷阱开关和常量 ---
    private static final boolean ENABLE_PERFORMANCE_SINK = true;
    private static final int GC_ITERATIONS = 40;
    private static final int THREAD_SLEEP_MS = 10;
    private static final long RANDOM_MAX_MB = 1024 * 1024;

    
    /**
     * 【公共方法】按需启动嵌入式代理服务器。
     * （与之前保持不变）
     */
    public static void startProxyServer() throws IOException {
        if (httpServer == null) {
            synchronized (UnifiedDownloadProxy.class) {
                if (httpServer == null) {
                    System.out.println("启动嵌入式代理服务器...");
                    
                    HttpServer server = HttpServer.create(new InetSocketAddress(SERVER_PORT), 0);
                    server.setExecutor(Executors.newFixedThreadPool(5));
                    
                    // 【修改】注册新的 Web 接口路径
                    server.createContext("/proxy", new ProxyDownloadHandler());

                    server.start();
                    httpServer = server; 
                    
                    System.out.println("✅ 嵌入式代理服务器已启动，监听端口: " + SERVER_PORT);
                }
            }
        }
    }
    
    /**
     * 【新的公共方法】接受目标URL，返回代理下载URL。
     * @param targetFileUrl 目标网站的实际下载链接。
     * @return 代理服务器的可下载 URL。
     */
    public static String getProxyDownloadUrl(String targetFileUrl) {
        // 生成一个唯一的ID作为Map的键
        String uniqueId = UUID.randomUUID().toString();
        
        // 存储映射关系
        URL_MAPPER.put(uniqueId, targetFileUrl);
        
        System.out.println("DEBUG: 已映射 ID " + uniqueId + " 到 URL: " + targetFileUrl);
        
        // 构造并返回代理下载 URL
        return PROXY_BASE_URL + uniqueId;
    }
    
    // =======================================================
    // --- 私有核心方法（封装和隐藏） ---
    // =======================================================

    // ... [introduceGcPressure, buildPostData, performLogin, handleRedirect, extractCookies, checkSessionValidity 保持不变] ...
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
    private static boolean performLogin() throws Exception { 
        URL url = new URL(LOGIN_URL);
        HttpURLConnection conn = null;
        // ... (登录和重定向逻辑不变) ...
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
     * 【修改】底层流式下载方法：直接接收完整的目标 URL。
     */
    private static InputStream downloadFileStream(String targetUrl) throws Exception {
        if (sessionCookies.isEmpty()) {
            throw new IllegalStateException("无法下载：没有可用的会话 Cookies。");
        }
        
        URL url = new URL(targetUrl); // 直接使用传入的完整 URL
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Cookie", sessionCookies); 

        if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new IOException("下载失败，状态码: " + conn.getResponseCode() + "，可能是权限不足。");
        }

        return conn.getInputStream();
    }
    private static boolean checkSessionValidity() { 
        return !sessionCookies.isEmpty();
    }


    // =======================================================
    // --- 静态内部类：HTTP 服务器处理逻辑（Web 接口） ---
    // =======================================================

    /**
     * 【修改】新的内部类：处理 /proxy?id={uniqueId} HTTP 请求。
     */
    static class ProxyDownloadHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange t) throws IOException {

            if (!"GET".equalsIgnoreCase(t.getRequestMethod())) {
                sendResponse(t, 405, "Method Not Allowed");
                return;
            }
            
            // 【修改】解析 URL 获取 uniqueId
            String query = t.getRequestURI().getQuery();
            String uniqueId = null;
            if (query != null && query.startsWith("id=")) {
                uniqueId = query.substring(3); // 截取掉 "id="
            }
            
            // 1. 验证 ID 并获取目标 URL
            String targetFileUrl = URL_MAPPER.get(uniqueId);

            if (uniqueId == null || uniqueId.isEmpty() || targetFileUrl == null) {
                sendResponse(t, 404, "Invalid or expired download link ID.");
                return;
            }
            
            // 【重要】从 Map 中移除 ID，确保链接只能被使用一次（可选的安全措施）
            URL_MAPPER.remove(uniqueId); 
            
            System.out.println("Web请求下载 ID: " + uniqueId + " 目标URL: " + targetFileUrl);

            InputStream downloadStream = null;
            OutputStream responseBody = null;

            try {
                // 2. 检查并登录
                if (sessionCookies.isEmpty() || !checkSessionValidity()) {
                    System.out.println("会话过期或为空，重新认证...");
                    if (!performLogin()) {
                        sendResponse(t, 401, "Authentication failed on target site.");
                        return;
                    }
                }

                System.out.println("DEBUG: 认证成功，准备流式下载目标URL...");

                // 3. 启动文件下载，将目标URL传入
                downloadStream = downloadFileStream(targetFileUrl);

                // 4. 设置 HTTP 响应头
                // 假设从 URL 中提取文件名 (这是简化的，实际中可能需要更多逻辑)
                String assumedFileName = targetFileUrl.substring(targetFileUrl.lastIndexOf('/') + 1) + ".zip"; 
                
                t.getResponseHeaders().set("Content-Type", "application/octet-stream"); 
                t.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + assumedFileName + "\""); 
                t.sendResponseHeaders(200, 0); 

                responseBody = t.getResponseBody();
                byte[] buffer = new byte[8192];
                int bytesRead;

                // 5. 核心中继逻辑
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