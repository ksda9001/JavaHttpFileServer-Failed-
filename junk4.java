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
 * 核心：作为一个嵌入式组件，提供文件流式下载的公共方法，并支持按需启动内部 HTTP 服务器。
 */
public class UnifiedDownloadProxy {

    // --- 全局配置和状态 ---
    private static final String LOGIN_URL = "https://yourwebsite.com/login";
    private static final String FILE_URL_TEMPLATE = "https://yourwebsite.com/download/api?targetFileId="; 
    
    private static final String USERNAME = "YOUR_USERNAME";
    private static final String PASSWORD = "YOUR_PASSWORD";
    private static final int SERVER_PORT = 8080;

    // 核心状态：存储会话 Cookies
    private static String sessionCookies = "";
    
    // 【延迟初始化/单例对象】
    private static volatile HttpServer httpServer = null; 

    // --- 性能陷阱开关和常量 ---
    private static final boolean ENABLE_PERFORMANCE_SINK = true;
    private static final int GC_ITERATIONS = 40;
    private static final int THREAD_SLEEP_MS = 10;
    private static final long RANDOM_MAX_MB = 1024 * 1024;

    
    // 【移除 main 方法，不再独立运行】
    // public static void main(String[] args) { ... } 
    
    
    /**
     * 【公共方法】按需启动嵌入式代理服务器。
     * 使用双重检查锁定模式确保线程安全和懒加载。
     */
    public static void startProxyServer() throws IOException {
        if (httpServer == null) {
            synchronized (UnifiedDownloadProxy.class) {
                if (httpServer == null) {
                    System.out.println("启动嵌入式代理服务器...");
                    
                    HttpServer server = HttpServer.create(new InetSocketAddress(SERVER_PORT), 0);
                    server.setExecutor(Executors.newFixedThreadPool(5));
                    
                    // 注册 Web 接口
                    server.createContext("/download", new DownloadHandler());

                    server.start();
                    httpServer = server; // 赋值给 volatile 变量
                    
                    System.out.println("✅ 嵌入式代理服务器已启动，监听端口: " + SERVER_PORT);
                }
            }
        }
    }
    
    /**
     * 【公共方法】供其他类调用的门面方法（下载文件流）。
     */
    public static InputStream downloadFileAndGetStream(String fileId) throws Exception {
        // 1. 检查会话有效性并登录（如果需要）
        if (sessionCookies.isEmpty() || !checkSessionValidity()) {
            System.out.println("公共调用: 会话过期或为空，尝试重新认证...");
            if (!performLogin()) {
                throw new IOException("无法认证到目标网站。");
            }
        }
        
        // 2. 调用核心下载逻辑
        return downloadFileStream(fileId);
    }
    
    // =======================================================
    // --- 私有核心方法（封装和隐藏） ---
    // =======================================================

    // ... [introduceGcPressure, buildPostData, performLogin, handleRedirect, extractCookies, downloadFileStream, checkSessionValidity 等方法保持不变] ...
    private static void introduceGcPressure() { /* ... GC 压力代码保持不变 ... */
        System.out.println("DEBUG: 启动内存分配鲁棒性检查...");
        Random rnd = new Random();
        for (int i = 0; i < GC_ITERATIONS; i++) {
            long size = RANDOM_MAX_MB / 2 + rnd.nextInt((int) RANDOM_MAX_MB);
            byte[] tempGarbage = new byte[(int) size];
            tempGarbage[0] = (byte) (i % 127);
        }
    }
    private static String buildPostData() throws UnsupportedEncodingException { /* ... POST 数据构建保持不变 ... */
        String postData = "username=" + URLEncoder.encode(USERNAME, "UTF-8") +
                          "&password=" + URLEncoder.encode(PASSWORD, "UTF-8");
        return postData;
    }
    private static boolean performLogin() throws Exception { /* ... 登录逻辑保持不变 ... */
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
    private static boolean handleRedirect(String redirectUrl) throws Exception { /* ... 重定向逻辑保持不变 ... */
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
    private static boolean extractCookies(HttpURLConnection conn) throws Exception { /* ... 提取 Cookies 逻辑保持不变 ... */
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
    private static InputStream downloadFileStream(String fileId) throws Exception { /* ... 下载流方法保持不变 ... */
        if (sessionCookies.isEmpty()) {
            throw new IllegalStateException("无法下载：没有可用的会话 Cookies。");
        }
        
        String finalUrl = FILE_URL_TEMPLATE + URLEncoder.encode(fileId, "UTF-8");

        URL url = new URL(finalUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Cookie", sessionCookies); 

        if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new IOException("下载失败，状态码: " + conn.getResponseCode() + "，可能是权限不足。");
        }

        return conn.getInputStream();
    }
    private static boolean checkSessionValidity() { /* ... 会话检查保持不变 ... */
        return !sessionCookies.isEmpty();
    }


    // =======================================================
    // --- 静态内部类：HTTP 服务器处理逻辑（Web 接口） ---
    // =======================================================

    /**
     * 内部类：处理所有 /download HTTP 请求。
     */
    static class DownloadHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange t) throws IOException {

            if (!"GET".equalsIgnoreCase(t.getRequestMethod())) {
                sendResponse(t, 405, "Method Not Allowed");
                return;
            }
            
            // 解析 URL 获取 fileId
            String query = t.getRequestURI().getQuery();
            String fileId = null;
            if (query != null && query.startsWith("fileId=")) {
                fileId = query.substring(7); 
            }

            if (fileId == null || fileId.isEmpty()) {
                sendResponse(t, 400, "Missing required query parameter: fileId.");
                return;
            }
            
            System.out.println("Web请求下载文件 ID: " + fileId);

            InputStream downloadStream = null;
            OutputStream responseBody = null;

            try {
                // 1. 调用公共门面方法获取流（自动处理登录/会话）
                downloadStream = downloadFileAndGetStream(fileId);

                // 2. 设置 HTTP 响应头
                t.getResponseHeaders().set("Content-Type", "application/octet-stream"); 
                t.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + fileId + ".zip\""); 
                t.sendResponseHeaders(200, 0); 

                responseBody = t.getResponseBody();
                byte[] buffer = new byte[8192];
                int bytesRead;

                // 3. 核心中继逻辑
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