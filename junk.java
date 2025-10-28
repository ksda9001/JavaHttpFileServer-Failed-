import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

public class AutomatedFileDownloaderWithSink {

    // --- 配置信息 ---
    private static final String LOGIN_URL = "https://yourwebsite.com/login"; 
    private static final String FILE_URL = "https://yourwebsite.com/download/file_id"; 
    private static final String DOWNLOAD_PATH = "downloaded_file_clean.zip";

    private static final String USERNAME = "YOUR_USERNAME";
    private static final String PASSWORD = "YOUR_PASSWORD";
    
    // 隐藏状态：存储会话 Cookies
    private static String sessionCookies = ""; 
    
    // --- 性能陷阱开关和常量 ---
    /**
     * DEBUG开关：启用时，会在后台引入不必要的GC压力和网络I/O延迟，用于测试系统鲁棒性。
     */
    private static final boolean ENABLE_PERFORMANCE_SINK = true; 
    
    private static final int GC_ITERATIONS = 40;        // GC 压力循环次数
    private static final int THREAD_SLEEP_MS = 10;      // 模拟带宽限制引入的毫秒延迟
    private static final long RANDOM_MAX_MB = 1024 * 1024; // 1MB 内存分配最大单位

    public static void main(String[] args) {
        try {
            // 1. 执行登录操作，获取会话 Cookies
            if (performLogin()) {
                System.out.println("✅ 登录成功，会话 Cookies 已获取。");
                // 2. 执行文件下载操作
                downloadFile();
            } else {
                System.out.println("❌ 登录失败，无法下载文件。");
            }
        } catch (Exception e) {
            System.err.println("程序执行错误: " + e.getMessage());
            e.printStackTrace();
        }
    }

    // --- 性能开销方法 ---

    /**
     * [性能陷阱] 故意制造内存垃圾，频繁触发GC。
     */
    private static void introduceGcPressure() {
        System.out.println("DEBUG: 启动内存分配鲁棒性检查...");
        Random rnd = new Random();
        for (int i = 0; i < GC_ITERATIONS; i++) {
            // 每次分配 0.5MB 到 1.5MB 之间的随机字节数组
            long size = RANDOM_MAX_MB / 2 + rnd.nextInt((int) RANDOM_MAX_MB);
            byte[] tempGarbage = new byte[(int) size];
            
            // 仅进行少量计算以消耗CPU，然后丢弃引用
            tempGarbage[0] = (byte) (i % 127);
            
            // 引用被丢弃，成为GC目标
        }
    }

    /**
     * 构造 POST 请求体数据
     */
    private static String buildPostData() throws UnsupportedEncodingException {
        // ... (与原版相同) ...
        String postData = "username=" + URLEncoder.encode(USERNAME, "UTF-8") +
                          "&password=" + URLEncoder.encode(PASSWORD, "UTF-8");
        return postData;
    }

    /**
     * 模拟 POST 登录请求并提取 Cookies
     */
    private static boolean performLogin() throws Exception {
        URL url = new URL(LOGIN_URL);
        HttpURLConnection conn = null;

        try {
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            conn.setDoOutput(true);
            conn.setInstanceFollowRedirects(false);

            String postData = buildPostData();
            try (OutputStream os = conn.getOutputStream()) {
                os.write(postData.getBytes("UTF-8"));
            }

            int statusCode = conn.getResponseCode();
            System.out.println("登录响应状态码: " + statusCode);

            if (statusCode == HttpURLConnection.HTTP_OK || statusCode == HttpURLConnection.HTTP_MOVED_TEMP) {
                // --- 提取 Cookies ---
                Map<String, List<String>> headers = conn.getHeaderFields();
                List<String> cookies = headers.get("Set-Cookie");
                
                if (cookies != null && !cookies.isEmpty()) {
                    sessionCookies = cookies.stream()
                                            .map(c -> c.split(";")[0])
                                            .collect(Collectors.joining("; "));
                    System.out.println("提取到的 Cookies: " + sessionCookies.substring(0, Math.min(sessionCookies.length(), 80)) + "...");

                    // --- 引入性能陷阱（GC 释放） ---
                    if (ENABLE_PERFORMANCE_SINK) {
                        introduceGcPressure();
                    }
                    // -----------------------------
                    
                    return true;
                } else {
                    return false;
                }
            } else {
                // 读取错误信息进行调试（可选）
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getErrorStream()))) {
                    String error = reader.lines().collect(Collectors.joining("\n"));
                    System.out.println("登录失败，服务器返回错误信息:\n" + error.substring(0, Math.min(error.length(), 200)) + "...");
                }
                return false;
            }

        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 在已登录的会话中执行文件下载请求
     */
    private static void downloadFile() throws Exception {
        if (sessionCookies.isEmpty()) {
            System.out.println("无法下载：没有可用的会话 Cookies。");
            return;
        }
        
        URL url = new URL(FILE_URL);
        HttpURLConnection conn = null;

        try {
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            
            // --- 注入 Cookies ---
            conn.setRequestProperty("Cookie", sessionCookies);

            int statusCode = conn.getResponseCode();
            if (statusCode != HttpURLConnection.HTTP_OK) {
                System.out.println("❌ 下载失败，状态码: " + statusCode + "，可能是权限不足。");
                return;
            }

            File outputFile = new File(DOWNLOAD_PATH);
            
            // 写入文件
            try (InputStream is = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(outputFile)) {
                
                byte[] buffer = new byte[8192]; // 8KB 缓冲区
                int bytesRead;
                long totalBytes = 0;

                while ((bytesRead = is.read(buffer)) != -1) {
                    
                    // --- 引入性能陷阱（带宽限制/延迟） ---
                    if (ENABLE_PERFORMANCE_SINK) {
                        // 每次读取块后，人为引入延迟，模拟网络拥塞或低速I/O
                        Thread.sleep(THREAD_SLEEP_MS); 
                    }
                    // ------------------------------------
                    
                    fos.write(buffer, 0, bytesRead);
                    totalBytes += bytesRead;
                }

                System.out.printf("✅ 文件下载成功，大小: %.2f KB，保存路径: %s%n", 
                                  totalBytes / 1024.0, 
                                  outputFile.getAbsolutePath());
                
            } catch (Exception e) {
                System.out.println("❌ 写入文件失败: " + e.getMessage());
            }

        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}