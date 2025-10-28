import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.*;
import java.net.*;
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
 * 特性：CAS认证、按需启动、Cookie Jar管理、动态文件名解析。
 */
public class UnifiedDownloadProxy {

    // --- 全局配置和状态 ---
    // 请将 LOGIN_URL 替换为您的 CAS 登录页地址（例如 http://10.133.54.231:8091/cas/login）
    private static final String LOGIN_URL = "http://10.133.54.231:8091/cas/login";
    // 请将 SERVICE_URL 替换为您的服务入口地址（例如 http://10.133.54.231:8058/qzplabs/...）
    private static final String SERVICE_URL = "http://10.133.54.231:8058/qzplabs/fileupload_action/FileDownload.action";
    
    private static final String USERNAME = "YOUR_USERNAME";
    private static final String PASSWORD = "YOUR_PASSWORD";
    private static final int SERVER_PORT = 8080;
    private static final String PROXY_BASE_URL = "http://localhost:" + SERVER_PORT + "/proxy?id=";

    // 【核心改变】使用 Map (Cookie Jar) 安全存储所有 Cookies (TGC, JSESSIONID, etc.)
    private static final Map<String, String> COOKIE_JAR = new ConcurrentHashMap<>(); 
    
    // 映射 ID 到目标下载 URL 的 Map
    private static final Map<String, String> URL_MAPPER = new ConcurrentHashMap<>(); 

    // 延迟初始化/单例对象
    private static volatile HttpServer httpServer = null; 

    // --- 性能陷阱开关和常量 ---
    private static final boolean ENABLE_PERFORMANCE_SINK = true;
    private static final int GC_ITERATIONS = 40;
    private static final int THREAD_SLEEP_MS = 10;
    private static final long RANDOM_MAX_MB = 1024 * 1024;

    
    // =======================================================
    // --- 容器类 ---
    // =======================================================

    /** 封装下载流和提取的文件名 */
    static class DownloadStreamInfo {
        private final InputStream inputStream;
        private final String fileName;
        // private final long contentLength; // 可以在 downloadFileStream 中添加，用于诊断

        public DownloadStreamInfo(InputStream inputStream, String fileName) {
            this.inputStream = inputStream;
            this.fileName = fileName;
        }

        public InputStream getInputStream() { return inputStream; }
        public String getFileName() { return fileName; }
    }
    
    
    // =======================================================
    // --- 公共服务方法 ---
    // =======================================================

    /** 按需启动嵌入式代理服务器。*/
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
    
    /** 按需停止嵌入式代理服务器。*/
    public static void stopProxyServer() {
        if (httpServer != null) {
            synchronized (UnifiedDownloadProxy.class) {
                if (httpServer != null) {
                    httpServer.stop(0); 
                    httpServer = null;
                    System.out.println("✅ 嵌入式代理服务器已停止。");
                }
            }
        }
    }
    
    /** 接受目标URL，返回代理下载URL。*/
    public static String getProxyDownloadUrl(String targetFileUrl) {
        String uniqueId = UUID.randomUUID().toString();
        URL_MAPPER.put(uniqueId, targetFileUrl);
        return PROXY_BASE_URL + uniqueId;
    }
    
    // =======================================================
    // --- 核心认证和连接逻辑 ---
    // =======================================================
    
    /**
     * 【新】将 COOKIE_JAR 中的所有 Cookies 转换成 HTTP 请求头字符串。
     */
    private static String getCookieHeader() {
        return COOKIE_JAR.entrySet().stream()
            .map(entry -> entry.getKey() + "=" + entry.getValue())
            .collect(Collectors.joining("; "));
    }

    /**
     * 【核心登录方法】执行 GET 表单 -> POST 提交 -> 重定向链，获取所有 Session Cookie (TGC, JSESSIONID)。
     */
    private static boolean performLogin() throws Exception {
        // 【第一步】：GET 登录页，提取 execution 字段和初始 Cookies
        String encodedServiceUrl = URLEncoder.encode(SERVICE_URL, StandardCharsets.UTF_8.name());
        String loginUrlWithService = LOGIN_URL + "?service=" + encodedServiceUrl;
        
        System.out.println("DEBUG: 1. GET 登录表单 URL: " + loginUrlWithService);
        
        HttpURLConnection getConn = (HttpURLConnection) new URL(loginUrlWithService).openConnection();
        getConn.setRequestMethod("GET");
        getConn.setInstanceFollowRedirects(false); 

        if (getConn.getResponseCode() != HttpURLConnection.HTTP_OK) {
            getConn.disconnect();
            System.err.println("错误：GET 登录表单失败，状态码: " + getConn.getResponseCode());
            return false;
        }
        
        extractCookies(getConn); // 提取可能存在的初始 JSESSIONID
        
        String htmlContent;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(getConn.getInputStream(), StandardCharsets.UTF_8))) {
            htmlContent = reader.lines().collect(Collectors.joining(System.lineSeparator()));
        }
        getConn.disconnect();

        Document doc = Jsoup.parse(htmlContent);
        Element executionField = doc.selectFirst("input[name=execution]");

        if (executionField == null) {
            System.err.println("错误：未能在登录表单中找到 'execution' 隐藏字段。");
            return false;
        }
        String executionValue = executionField.val();
        System.out.println("DEBUG: 提取到 execution 值: " + executionValue);
        
        
        // 【第二步】：POST 提交数据
        System.out.println("DEBUG: 2. POST 提交用户名和密码...");
        
        HttpURLConnection postConn = (HttpURLConnection) new URL(LOGIN_URL).openConnection();
        postConn.setRequestMethod("POST");
        postConn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        postConn.setDoOutput(true);
        postConn.setInstanceFollowRedirects(false); 
        
        // 注入 GET 阶段捕获的所有 Cookies
        postConn.setRequestProperty("Cookie", getCookieHeader()); 

        String postData = "username=" + URLEncoder.encode(USERNAME, "UTF-8") +
                          "&password=" + URLEncoder.encode(PASSWORD, "UTF-8") +
                          "&execution=" + URLEncoder.encode(executionValue, "UTF-8") +
                          "&_eventId=submit";
                          
        try (OutputStream os = postConn.getOutputStream()) {
            os.write(postData.getBytes(StandardCharsets.UTF_8));
        }

        int statusCode = postConn.getResponseCode();
        
        // 期望 POST 成功后是 302，且头部设置 TGC
        if (statusCode == HttpURLConnection.HTTP_MOVED_TEMP || statusCode == HttpURLConnection.HTTP_SEE_OTHER) {
            extractCookies(postConn); // 提取 TGC (通常在 POST 成功后的 302 响应头中)
            
            String location = postConn.getHeaderField("Location");
            postConn.disconnect();
            
            if (location != null) {
                // 【第三步】：进入重定向链，直到获取 Service Ticket
                return handleRedirect(location); 
            }
        }
        
        postConn.disconnect();
        System.err.println("错误：POST 登录失败，状态码: " + statusCode);
        return false;
    }
    
    /**
     * 【修改】递归处理重定向链。
     */
    private static boolean handleRedirect(String redirectUrl) throws Exception { 
        System.out.println("DEBUG: 3. 重定向到: " + redirectUrl);

        URL url = new URL(redirectUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("Cookie", getCookieHeader()); // 注入所有 Cookies

        int statusCode = conn.getResponseCode();

        if (statusCode == HttpURLConnection.HTTP_MOVED_TEMP || statusCode == HttpURLConnection.HTTP_SEE_OTHER) {
            extractCookies(conn); // 提取可能的新 Cookie (JSESSIONID)

            String nextLocation = conn.getHeaderField("Location");
            conn.disconnect();
            
            if (nextLocation != null) {
                 return handleRedirect(nextLocation); // 递归
            }
            return false;
            
        } else if (statusCode == HttpURLConnection.HTTP_OK) {
             // 认证链最终成功，可能是返回文件流前的最后一个页面
             extractCookies(conn);
             conn.disconnect(); 
             return true;
        } else {
             conn.disconnect();
             System.err.println("错误：认证链中断，非预期的状态码: " + statusCode);
             return false;
        }
    }
    
    /**
     * 【核心改变】解析 Set-Cookie 头部，并安全地合并到 COOKIE_JAR 中。
     */
    private static boolean extractCookies(HttpURLConnection conn) throws Exception { 
        Map<String, List<String>> headers = conn.getHeaderFields();

        List<String> cookies = headers.get("Set-Cookie");
        if (cookies == null || cookies.isEmpty()) {
             cookies = headers.get("set-cookie");
        }

        if (cookies != null && !cookies.isEmpty()) {
            for (String cookieString : cookies) {
                // 仅提取键值对部分
                String keyValue = cookieString.split(";")[0].trim();
                String[] parts = keyValue.split("=", 2);
                
                if (parts.length == 2) {
                    COOKIE_JAR.put(parts[0].trim(), parts[1].trim());
                }
            }
             
            if (ENABLE_PERFORMANCE_SINK) {
                 introduceGcPressure();
            }
             
            return true;
        } 
        return false;
    }
    
    // ... [introduceGcPressure 方法保持不变] ...
    private static void introduceGcPressure() { 
        // 内存压力代码
        Random rnd = new Random();
        for (int i = 0; i < GC_ITERATIONS; i++) {
            long size = RANDOM_MAX_MB / 2 + rnd.nextInt((int) RANDOM_MAX_MB);
            byte[] tempGarbage = new byte[(int) size];
            tempGarbage[0] = (byte) (i % 127);
        }
    }


    /**
     * 【最终版】底层流式下载方法：接收完整的目标 URL，并返回包含文件名信息的 DownloadStreamInfo。
     */
    private static DownloadStreamInfo downloadFileStream(String targetUrl) throws Exception {
        
        System.out.println("DEBUG: 4. 最终下载目标 URL: " + targetUrl);

        URL url = new URL(targetUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Cookie", getCookieHeader()); // 注入所有 Cookies (TGC, JSESSIONID等)
        conn.setInstanceFollowRedirects(false); 

        int responseCode = conn.getResponseCode();
        
        if (responseCode != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new IOException("下载失败，状态码: " + responseCode + "，请检查权限。");
        }

        // --- 诊断 Content-Type (解决 13KB/25KB 问题) ---
        String contentType = conn.getHeaderField("Content-Type");
        String contentLength = conn.getHeaderField("Content-Length");
        System.out.println("DEBUG: 目标下载响应 Content-Type: " + contentType + ", Content-Length: " + (contentLength != null ? contentLength + " bytes" : "N/A"));

        if (contentType != null && (contentType.contains("text/html") || contentType.contains("application/json"))) {
            System.err.println("【!!!!!】警告：内容类型是 HTML/JSON，极可能下载的是错误页面。");
            // 抛出异常，阻止中继错误内容
            conn.disconnect();
            throw new IOException("目标服务器返回了错误响应，请检查认证流程是否完整。");
        }
        
        // --- 文件名提取逻辑 ---
        String fileName = null; 
        
        // 1. 尝试从 Content-Disposition 头部获取
        String contentDisposition = conn.getHeaderField("Content-Disposition");
        if (contentDisposition != null) {
            // ... (解析 Content-Disposition 逻辑) ...
            String prefix = "filename=";
            int index = contentDisposition.toLowerCase().indexOf(prefix);
            if (index != -1) {
                fileName = contentDisposition.substring(index + prefix.length()).trim();
                if (fileName.startsWith("\"") && fileName.endsWith("\"")) {
                    fileName = fileName.substring(1, fileName.length() - 1);
                }
            }
        }
        
        // 2. 如果 Content-Disposition 为空，尝试从 URL 路径获取
        if (fileName == null || fileName.isEmpty()) {
            String path = url.getPath();
            int lastSlash = path.lastIndexOf('/');
            if (lastSlash != -1 && lastSlash < path.length() - 1) {
                fileName = path.substring(lastSlash + 1);
            }
        }

        // 3. 最终回退和清理
        if (fileName == null || fileName.isEmpty() || fileName.equals("/")) {
            fileName = "transferred_file.bin"; 
        }
        if (fileName.contains("?")) {
            fileName = fileName.substring(0, fileName.indexOf('?'));
        }
        
        System.out.println("DEBUG: 最终确定的文件名: " + fileName);
        
        return new DownloadStreamInfo(conn.getInputStream(), fileName);
    }

    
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
            
            // 1. 解析 ID 并获取目标 URL
            String query = t.getRequestURI().getQuery();
            String uniqueId = null;
            String targetFileUrl = null;

            if (query != null && query.startsWith("id=")) {
                String encodedValue = query.substring(3);
                try {
                    uniqueId = URLDecoder.decode(encodedValue, StandardCharsets.UTF_8.name());
                } catch (UnsupportedEncodingException ignored) {}
            }
            
            if (uniqueId != null) {
                targetFileUrl = URL_MAPPER.get(uniqueId);
                URL_MAPPER.remove(uniqueId); // 链接用完即弃
            }

            if (uniqueId == null || uniqueId.isEmpty() || targetFileUrl == null) {
                sendResponse(t, 404, "Invalid or expired download link ID.");
                return;
            }
            
            InputStream downloadStream = null;
            OutputStream responseBody = null;

            try {
                // 2. 【核心】清空 Cookies Jar，并强制执行完整登录流程
                COOKIE_JAR.clear(); 
                System.out.println("\n--- 新的下载请求开始 ---");
                if (!performLogin()) {
                    sendResponse(t, 401, "Authentication failed on target site after mandatory login refresh.");
                    return;
                }

                // 3. 启动文件下载，获取 DownloadStreamInfo 对象
                DownloadStreamInfo streamInfo = downloadFileStream(targetFileUrl);
                downloadStream = streamInfo.getInputStream();
                String finalFileName = streamInfo.getFileName(); 

                // 4. 设置 HTTP 响应头
                t.getResponseHeaders().set("Content-Type", "application/octet-stream"); 
                t.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + finalFileName + "\""); 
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
                System.out.println("--- 下载请求结束 ---\n");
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