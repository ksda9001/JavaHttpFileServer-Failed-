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

public class UnifiedDownloadProxy {

    // --- 全局配置和状态 ---
    private static final String LOGIN_URL = "https://yourwebsite.com/login";
    
    // 【修改点 1】 FILE_URL 模板化：包含一个占位符，例如 targetFileId={fileId}
    // 请根据您目标网站的实际下载链接格式进行修改！
    private static final String FILE_URL_TEMPLATE = "https://yourwebsite.com/download/api?targetFileId="; 
    
    private static final String USERNAME = "YOUR_USERNAME";
    private static final String PASSWORD = "YOUR_PASSWORD";
    private static final int SERVER_PORT = 8080;

    private static String sessionCookies = "";

    // --- 性能陷阱开关和常量 ---
    private static final boolean ENABLE_PERFORMANCE_SINK = true;
    private static final int GC_ITERATIONS = 40;
    private static final int THREAD_SLEEP_MS = 10;
    private static final long RANDOM_MAX_MB = 1024 * 1024;

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(SERVER_PORT), 0);
        server.setExecutor(Executors.newFixedThreadPool(5));
        
        server.createContext("/download", new DownloadHandler());

        server.start();
        System.out.println("✅ 统一代理服务器已启动，监听端口: " + SERVER_PORT);
        System.out.println("请使用查询参数访问，例如: http://localhost:" + SERVER_PORT + "/download?fileId=REPORT_ID");
    }

    // --- 客户端/认证逻辑（保持不变） ---
    
    // ... [introduceGcPressure, buildPostData, performLogin, handleRedirect, extractCookies 等方法保持不变] ...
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
     * 【修改点 2】下载方法接收 fileId，并构建最终的下载 URL。
     */
    private static InputStream downloadFileStream(String fileId) throws Exception {
        if (sessionCookies.isEmpty()) {
            throw new IllegalStateException("无法下载：没有可用的会话 Cookies。");
        }
        
        // 拼接最终的下载 URL，并确保 fileId 经过 URL 编码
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


    // --- 服务器处理逻辑 ---

    static class DownloadHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange t) throws IOException {

            if (!"GET".equalsIgnoreCase(t.getRequestMethod())) {
                sendResponse(t, 405, "Method Not Allowed");
                return;
            }
            
            // 【修改点 3】解析 URL 获取 fileId
            String query = t.getRequestURI().getQuery();
            String fileId = null;
            if (query != null) {
                // 简单的查询参数解析，寻找 "fileId="
                String[] pairs = query.split("&");
                for (String pair : pairs) {
                    if (pair.startsWith("fileId=")) {
                        fileId = pair.substring(7); // 截取掉 "fileId="
                        break;
                    }
                }
            }

            if (fileId == null || fileId.isEmpty()) {
                sendResponse(t, 400, "Missing required query parameter: fileId. Example: /download?fileId=XYZ");
                return;
            }
            
            System.out.println("请求下载文件 ID: " + fileId);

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

                System.out.println("DEBUG: 认证成功，准备流式下载 " + fileId + "...");

                // 2. 启动文件下载，将 fileId 传入
                downloadStream = downloadFileStream(fileId);

                // 3. 设置 HTTP 响应头
                t.getResponseHeaders().set("Content-Type", "application/octet-stream"); // 通用二进制流
                t.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + fileId + ".zip\""); // 假设文件名是 fileId.zip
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
                System.err.println("下载或传输过程中出错: " + e.getMessage());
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

        private boolean checkSessionValidity() {
            return !sessionCookies.isEmpty();
        }
    }
}