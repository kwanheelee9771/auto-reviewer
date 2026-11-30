package com.autopublisher;

import okhttp3.*;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class UniversalCurationPublisher {

    private static final String OPENAI_API_KEY = System.getenv("OPENAI_API_KEY");
    private static final String CP_ACCESS_KEY = System.getenv("COUPANG_ACCESS_KEY") != null ? System.getenv("COUPANG_ACCESS_KEY").trim() : "";
    private static final String CP_SECRET_KEY = System.getenv("COUPANG_SECRET_KEY") != null ? System.getenv("COUPANG_SECRET_KEY").trim() : "";
    private static final String ALI_APP_KEY = System.getenv("ALI_APP_KEY") != null ? System.getenv("ALI_APP_KEY").trim() : "";
    private static final String ALI_APP_SECRET = System.getenv("ALI_APP_SECRET") != null ? System.getenv("ALI_APP_SECRET").trim() : "";
    private static final String ALI_TRACKING_ID = System.getenv("ALI_TRACKING_ID") != null ? System.getenv("ALI_TRACKING_ID").trim() : "";

    private static final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build();

    static class CategoryRule {
        String keyword;       // 글로벌(영문) 검색어
        String keywordKr;     // 한국(국문) 검색어
        String minPriceKrw;
        List<String> excludeWords;

        public CategoryRule(String keyword, String keywordKr, String minPriceKrw, String... excludeWords) {
            this.keyword = keyword;
            this.keywordKr = keywordKr;
            this.minPriceKrw = minPriceKrw;
            this.excludeWords = Arrays.asList(excludeWords);
        }
    }

    static class Product {
        String name; String price; String url; String source; String imageUrl;
        public Product(String name, String price, String url, String source, String imageUrl) {
            this.name = name.replaceAll("<[^>]*>", ""); this.price = price; this.url = url; this.source = source; this.imageUrl = imageUrl;
        }
    }

    // --- [1] 쿠팡 파트너스 API (한국 타겟) ---
    public static List<Product> searchCoupang(CategoryRule rule, int limit) { // 오타 수정 완료
        List<Product> list = new ArrayList<>();
        if (CP_ACCESS_KEY.isEmpty() || CP_SECRET_KEY.isEmpty()) return list;

        try {
            String method = "GET";
            String path = "/v2/providers/affiliate_open_api/apis/openapi/products/search";
            String encodedKeyword = java.net.URLEncoder.encode(rule.keywordKr, "UTF-8").replace("+", "%20");

            // [핵심 해결] 서명용(물음표 제외)과 통신용(물음표 포함) 문자열 분리
            String queryForHmac = "keyword=" + encodedKeyword + "&limit=" + limit;
            String queryForUrl = "?" + queryForHmac;

            String datetime = ZonedDateTime.now(ZoneId.of("UTC")).format(DateTimeFormatter.ofPattern("yyMMdd'T'HHmmss'Z'"));

            // 암호를 만들 때는 '?'가 빠진 queryForHmac 결합
            String message = datetime + method + path + queryForHmac;

            SecretKeySpec secretKeySpec = new SecretKeySpec(CP_SECRET_KEY.getBytes("UTF-8"), "HmacSHA256");
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secretKeySpec);

            byte[] rawHmac = mac.doFinal(message.getBytes("UTF-8"));
            StringBuilder hexString = new StringBuilder();
            for (byte b : rawHmac) {
                hexString.append(String.format("%02x", b));
            }
            String signature = hexString.toString();

            String authorization = "CEA algorithm=HmacSHA256, access-key=" + CP_ACCESS_KEY + ", signed-date=" + datetime + ", signature=" + signature;

            // 실제 통신을 보낼 때는 '?'가 포함된 queryForUrl 결합
            Request request = new Request.Builder()
                    .url("https://api-gateway.coupang.com" + path + queryForUrl)
                    .header("Authorization", authorization)
                    .header("Content-Type", "application/json;charset=UTF-8").get().build();

            try (Response response = client.newCall(request).execute()) {
                if (response.isSuccessful() && response.body() != null) {
                    JsonObject res = JsonParser.parseString(response.body().string()).getAsJsonObject();
                    if (res.has("data") && !res.get("data").isJsonNull()) {
                        com.google.gson.JsonArray items = res.getAsJsonObject("data").getAsJsonArray("productData");
                        for (int i = 0; i < items.size(); i++) {
                            JsonObject item = items.get(i).getAsJsonObject();
                            String title = item.get("productName").getAsString();
                            boolean isExcluded = rule.excludeWords.stream().anyMatch(w -> title.toLowerCase().contains(w));
                            if (!isExcluded) {
                                list.add(new Product(title, item.get("productPrice").getAsString(), item.get("productUrl").getAsString(), "Coupang", item.get("productImage").getAsString()));
                            }
                        }
                    }
                } else {
                    System.out.println("❌ 쿠팡 API 거절 코드: " + response.code());
                    if (response.body() != null) System.out.println("❌ 쿠팡 API 에러 상세: " + response.body().string());
                }
            }
        } catch (Exception e) { System.out.println("⚠️ 쿠팡 API 에러: " + e.getMessage()); }
        return list;
    }

    // --- [2] 알리익스프레스 API (글로벌 타겟) ---
    public static List<Product> searchAliExpress(CategoryRule rule, int limit) {
        List<Product> list = new ArrayList<>();
        if (ALI_APP_KEY.isEmpty()) return list;

        try {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            sdf.setTimeZone(java.util.TimeZone.getTimeZone("GMT+8"));

            java.util.Map<String, String> params = new java.util.TreeMap<>();
            params.put("method", "aliexpress.affiliate.product.query");
            params.put("app_key", ALI_APP_KEY);
            params.put("sign_method", "md5");
            params.put("timestamp", sdf.format(new java.util.Date()));
            params.put("format", "json");
            params.put("v", "2.0");
            params.put("keywords", rule.keyword);
            params.put("target_language", "EN");
            params.put("target_currency", "KRW");
            params.put("min_sale_price", rule.minPriceKrw);
            params.put("tracking_id", ALI_TRACKING_ID);
            params.put("page_size", "20");
            params.put("sort", "LAST_VOLUME_DESC");

            StringBuilder signStr = new StringBuilder(ALI_APP_SECRET);
            for (java.util.Map.Entry<String, String> entry : params.entrySet()) signStr.append(entry.getKey()).append(entry.getValue());
            signStr.append(ALI_APP_SECRET);

            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(signStr.toString().getBytes("UTF-8"));
            StringBuilder signHex = new StringBuilder();
            for (byte b : digest) signHex.append(String.format("%02X", b));
            params.put("sign", signHex.toString());

            HttpUrl.Builder urlBuilder = HttpUrl.parse("https://api-sg.aliexpress.com/sync").newBuilder();
            for (java.util.Map.Entry<String, String> entry : params.entrySet()) urlBuilder.addQueryParameter(entry.getKey(), entry.getValue());

            Request request = new Request.Builder().url(urlBuilder.build()).get().build();
            try (Response response = client.newCall(request).execute()) {
                if (response.isSuccessful() && response.body() != null) {
                    JsonObject res = JsonParser.parseString(response.body().string()).getAsJsonObject();
                    if (res.has("aliexpress_affiliate_product_query_response")) {
                        JsonObject queryRes = res.getAsJsonObject("aliexpress_affiliate_product_query_response");
                        if (queryRes.getAsJsonObject("resp_result").get("resp_code").getAsInt() == 200) {
                            com.google.gson.JsonArray items = queryRes.getAsJsonObject("resp_result").getAsJsonObject("result").getAsJsonObject("products").getAsJsonArray("product");
                            for (int i = 0; i < items.size() && list.size() < limit; i++) {
                                JsonObject item = items.get(i).getAsJsonObject();
                                String title = item.get("product_title").getAsString();
                                String titleLower = title.toLowerCase();
                                if (titleLower.contains("replacement") || titleLower.contains("part") || titleLower.contains("accessory")) continue;
                                boolean isExcluded = rule.excludeWords.stream().anyMatch(titleLower::contains);
                                if (isExcluded) continue;

                                list.add(new Product(title, item.get("target_sale_price").getAsString(), item.get("promotion_link").getAsString(), "AliExpress", item.has("product_main_image_url") ? item.get("product_main_image_url").getAsString() : ""));
                            }
                        }
                    }
                }
            }
        } catch (Exception e) { System.out.println("⚠️ 알리 API 에러: " + e.getMessage()); }
        return list;
    }

    // --- [3] AI 리뷰 작성 (언어 분리 및 매력적인 제목 생성) ---
    public static String generateAiReview(String keyword, List<Product> products, boolean isKorean) throws Exception {
        StringBuilder prompt = new StringBuilder();
        if (isKorean) {
            prompt.append("당신은 IT/가전 전문 테크 리뷰어입니다. 아래 5개 제품 데이터를 바탕으로 구매 전환율이 높은 실사용 중심 큐레이션 글을 마크다운으로 작성하세요.\n\n");
            for (int i = 0; i < products.size(); i++) prompt.append(i + 1).append(". ").append(products.get(i).name).append("\n");
            prompt.append("\n[작성 지침]\n")
                    .append("- 맨 첫 줄(# 제목)은 'Top 5', '완벽 가이드' 같은 뻔한 문구를 쓰지 말고, 소비자의 고민을 짚어주는 실사용형 제목으로 작성할 것. (예: 2026 원룸 공기청정기 필터 교체 쉬운 가성비 모델 비교)\n")
                    .append("- 기준 연도: 반드시 2026년 기준 최신 정보로 서술할 것.\n")
                    .append("- 서론: 해당 기기 구매 시 가장 많이 겪는 선택 고민 해결 팁 (2~3문장)\n")
                    .append("- 본문: 각 제품의 하드웨어 스펙(소재, 연결성, 내구성, 가성비) 위주 장단점 분석\n")
                    .append("- 결론: 용도별(사무용/가성비/입문자용) 1줄 선택 가이드\n")
                    .append("- 언어: 100% 자연스러운 한국어");
        } else {
            prompt.append("You are a professional IT hardware and tech gadget reviewer. Write a high-converting buying guide in Markdown based on these 5 products.\n\n");
            for (int i = 0; i < products.size(); i++) prompt.append(i + 1).append(". ").append(products.get(i).name).append("\n");
            prompt.append("\n[STRICT CONSTRAINTS & SEO GUIDELINES]\n")
                    .append("1. FIRST LINE (# Title): Catchy, practical buyer's headline without clickbait.\n")
                    .append("2. HARDWARE SPECS ONLY: Focus strictly on build quality, connection (BT/2.4G/Type-C), battery life, switches/sensors, and desk ergonomics.\n")
                    .append("3. NO UNRELATED WORDS: Do NOT use lifestyle/wellness buzzwords like 'yoga', 'organic', 'healthy', 'diet'.\n")
                    .append("4. Current year is strictly 2026.\n")
                    .append("5. Language: Entirely in clear, technical English.");
        }

        JsonObject message = new JsonObject(); message.addProperty("role", "user"); message.addProperty("content", prompt.toString());
        com.google.gson.JsonArray messages = new com.google.gson.JsonArray(); messages.add(message);
        JsonObject jsonBody = new JsonObject(); jsonBody.addProperty("model", "gpt-4o-mini"); jsonBody.add("messages", messages);

        Request request = new Request.Builder()
                .url("https://api.openai.com/v1/chat/completions")
                .header("Authorization", "Bearer " + OPENAI_API_KEY).post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), jsonBody.toString())).build();
        try (Response response = client.newCall(request).execute()) {
            return JsonParser.parseString(response.body().string()).getAsJsonObject().getAsJsonArray("choices").get(0).getAsJsonObject().getAsJsonObject("message").get("content").getAsString();
        }
    }

    // --- [4] 마크다운 파일 저장 (폴더 분리 및 공정위 문구 준수) ---
    public static void saveMarkdown(String titleTopic, String content, List<Product> products, String folderName, boolean isKorean) throws Exception {
        Date now = new Date();
        String dateFormatted = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX").format(now);
        String fileDatePrefix = new SimpleDateFormat("yyyy-MM-dd").format(now);

        StringBuilder md = new StringBuilder();
        md.append("---\n");

        // 1. [핵심 수정] 한국어 포스팅 제목에 (광고) 명시
        String engTitle = "Top 5 Best " + titleTopic + " for Desk Setup (2026 Buyer's Guide)";
        String korTitle = "[광고] 2026 가성비 " + titleTopic + " 추천 Top 5 비교 및 실사용 가이드";

        md.append("title: \"").append(isKorean ? korTitle : engTitle).append("\"\n");

        //md.append("title: \"").append(isKorean ? "[광고] 가성비 최고! 추천 " + titleTopic + " Top 5" : "Top 5 Best " + titleTopic + " (Highly Recommended)").append("\"\n");
        md.append("date: ").append(dateFormatted).append("\n");
        md.append("categories: [\"").append(isKorean ? "IT/가전" : "Tech Gadgets").append("\"]\n");
        md.append("tags: [\"").append(titleTopic).append(isKorean ? "\", \"추천\", \"리뷰\"]\n" : "\", \"Review\", \"Best Deals\"]\n");
        if (!products.isEmpty() && !products.get(0).imageUrl.isEmpty()) {
            md.append("cover:\n  image: \"").append(products.get(0).imageUrl).append("\"\n");
        }
        md.append("---\n\n");

        // 2. [핵심 수정] 본문이 시작되기 전, 최상단에 굵고 명확하게 쿠팡 파트너스 대가성 문구 삽입
        if (isKorean) {
            md.append("> **이 포스팅은 쿠팡 파트너스 활동의 일환으로, 이에 따른 일정액의 수수료를 제공받습니다.**\n\n");

            if (!products.isEmpty()) {
                Product topPick = products.get(0);
                md.append("### ⚡ 바쁜 분들을 위한 오늘의 가성비 1순위 추천\n")
                        .append("* **제품명:** ").append(topPick.name).append("\n")
                        .append("* 👉 **[쿠팡에서 로켓배송 최저가 및 리뷰 바로 확인하기](").append(topPick.url).append(")**\n\n---\n\n");
            }
        }

        md.append(content).append("\n\n---\n");
        md.append(isKorean ? "### 🛒 최저가 및 상세 정보 확인하기\n\n" : "### 🛒 Best Deals & Latest Prices\n\n");

        for (int i = 0; i < products.size(); i++) {
            Product p = products.get(i);
            md.append("#### ").append(i + 1).append(". ").append(p.name).append("\n\n");
            if (!p.imageUrl.isEmpty()) md.append("<img src=\"").append(p.imageUrl).append("\" width=\"400\" style=\"border-radius:8px; margin-bottom:10px;\" />\n\n");
            md.append("👉 **[").append(isKorean ? p.source + "에서 현재 가격 확인하기" : "Check Current Price on " + p.source).append("](").append(p.url).append(")**\n\n");
        }

        // 3. 하단 글로벌(알리)용 문구 유지 (한국어는 상단에 명시했으므로 글로벌만 출력)
        md.append("---\n<br>");
        if (!isKorean) {
            md.append("<span style='font-size:12px; color:#888;'>*Disclosure: This post contains affiliate links. We may earn a commission at no extra cost to you.</span>\n");
        }

        File dir = new File("posts/" + folderName);
        if (!dir.exists()) dir.mkdirs();

        String safeName = titleTopic.toLowerCase().replaceAll("[^a-z0-9가-힣]", "-").replaceAll("-+", "-");
        Path filePath = Paths.get("posts/" + folderName, fileDatePrefix + "-" + safeName + ".md");
        Files.write(filePath, md.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("✅ 저장 완료 (" + folderName + "): " + filePath.toAbsolutePath());
    }

    // --- [3-B 신규] AI 정보성 해결 가이드 작성 (서치콘솔 기회 키워드 전용) ---
    public static String generateAiInfoGuide(String targetKeyword, boolean isKorean) throws Exception {
        StringBuilder prompt = new StringBuilder();
        if (isKorean) {
            prompt.append("당신은 IT/테크 실무 엔지니어이자 파워유저입니다. 다음 검색 키워드에 대해 독자의 가려운 곳을 긁어주는 깊이 있는 문제 해결/사용 꿀팁 가이드를 마크다운으로 작성하세요.\n\n")
                    .append("타겟 검색어: ").append(targetKeyword).append("\n\n")
                    .append("[작성 지침]\n")
                    .append("- 기준 연도: 반드시 2026년 기준 최신 OS/하드웨어 환경 기준으로 작성할 것.\n")
                    .append("- 구성: 1. 문제 원인 및 증상 요약 / 2. 단계별 해결 방법 (Step-by-Step 실전 팁) / 3. 실패 시 대안 및 추가 팁\n")
                    .append("- 톤앤매너: 군더더기 없이 명확하고 실용적인 테크 블로그 스타일\n")
                    .append("- 언어: 100% 자연스러운 한국어");
        } else {
            prompt.append("You are an experienced IT hardware and tech support expert. Write an authoritative, step-by-step troubleshooting or optimization guide in Markdown based on the keyword below.\n\n")
                    .append("Target Keyword: ").append(targetKeyword).append("\n\n")
                    .append("[STRICT GUIDELINES]\n")
                    .append("1. STRUCTURE: Quick summary -> Step-by-step actionable walkthrough -> Alternative tips.\n")
                    .append("2. HARDWARE / TECH FOCUSED: Keep it strictly practical, zero fluff. No unrelated wellness or diet talk.\n")
                    .append("3. CURRENT YEAR: Strictly 2026.\n")
                    .append("4. Language: Natural, technical English.");
        }

        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", prompt.toString());

        com.google.gson.JsonArray messages = new com.google.gson.JsonArray();
        messages.add(message);

        JsonObject jsonBody = new JsonObject();
        jsonBody.addProperty("model", "gpt-4o-mini");
        jsonBody.addProperty("temperature", 0.3);
        jsonBody.add("messages", messages);

        Request request = new Request.Builder()
                .url("https://api.openai.com/v1/chat/completions")
                .header("Authorization", "Bearer " + OPENAI_API_KEY)
                .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), jsonBody.toString()))
                .build();

        try (Response response = client.newCall(request).execute()) {
            return JsonParser.parseString(response.body().string())
                    .getAsJsonObject().getAsJsonArray("choices").get(0)
                    .getAsJsonObject().getAsJsonObject("message").get("content").getAsString();
        }
    }

    // --- [4-B 신규] 마크다운 파일 저장: 정보성 가이드 (내부 링크 포함) ---
    public static void saveInfoGuideMarkdown(String targetKeyword, String content, String folderName, boolean isKorean, String baseTheme) throws Exception {
        Date now = new Date();
        String dateFormatted = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX").format(now);
        String fileDatePrefix = new SimpleDateFormat("yyyy-MM-dd").format(now);

        StringBuilder md = new StringBuilder();
        md.append("---\n");

        // 네이버 검색 결과 노출 시 클릭률(CTR)을 높이는 실용형 제목
        String title = isKorean
                ? targetKeyword + " 자가 해결 및 관리 가이드 (2026)"
                : "How to Fix & Optimize " + targetKeyword + " (2026 Practical Guide)";

        md.append("title: \"").append(title).append("\"\n");
        md.append("date: ").append(dateFormatted).append("\n");
        md.append("categories: [\"").append(isKorean ? "테크 팁" : "Tech Tips").append("\"]\n");
        md.append("tags: [\"").append(targetKeyword).append(isKorean ? "\", \"가이드\", \"해결방법\"]\n" : "\", \"Guide\", \"Troubleshooting\"]\n");
        md.append("---\n\n");

        md.append(content).append("\n\n---\n");

        // [내부 링크 생성]
        String exactPostUrl = findExactCurationPostUrl(folderName, baseTheme);

        if (isKorean) {
            md.append("### 📌 함께 보면 좋은 추천 장비 가이드\n\n");
            if (exactPostUrl != null) {
                md.append("> ").append(baseTheme).append(" 교체나 신규 구매를 고민 중이시라면 실사용 성능이 검증된 인기 모델을 확인해 보세요.\n\n")
                        .append("👉 **[2026 실사용 기준 ").append(baseTheme).append(" 추천 비교 가이드](").append(exactPostUrl).append(")**\n\n");
            } else {
                md.append("> 가성비와 실사용 평가를 종합한 최신 IT/가전 기기 비교 정보는 아래 카테고리에서 확인하실 수 있습니다.\n\n")
                        .append("👉 **[IT/가전 추천 가이드 전체 모음 보러가기](/categories/it-가전/)**\n\n");
            }
        } else {
            md.append("### 📌 Related Tech Recommendations\n\n");
            if (exactPostUrl != null) {
                md.append("> Upgrading your setup? Check out our latest hands-on comparison and verified selections:\n\n")
                        .append("👉 **[Check Out Related Tech Gear Top 5 Buyer's Guide](").append(exactPostUrl).append(")**\n\n");
            } else {
                md.append("> Looking for reliable gear? Explore our curated tech reviews and buyer's guides:\n\n")
                        .append("👉 **[Explore Tech Gadgets Buyer's Guides](/categories/tech-gadgets/)**\n\n");
            }
        }

        File dir = new File("posts/" + folderName);
        if (!dir.exists()) dir.mkdirs();

        String safeName = targetKeyword.toLowerCase().replaceAll("[^a-z0-9가-힣]", "-").replaceAll("-+", "-");
        Path filePath = Paths.get("posts/" + folderName, fileDatePrefix + "-guide-" + safeName + ".md");
        Files.write(filePath, md.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("✅ [정보성 가이드 저장 완료] (" + folderName + "): " + filePath.toAbsolutePath());
    }

    /**
     * posts 또는 content/posts 디렉터리를 스캔하여
     * 테마 관련 글을 매칭. 서치콘솔의 롱테일 키워드 대응.
     */
    private static String findExactCurationPostUrl(String folderName, String theme) {
        try {
            File dir = new File("content/posts/" + folderName);
            if (!dir.exists() || !dir.isDirectory()) {
                dir = new File("posts/" + folderName);
            }
            if (!dir.exists() || !dir.isDirectory()) {
                dir = new File(System.getProperty("user.dir"), "content/posts/" + folderName);
            }
            if (!dir.exists() || !dir.isDirectory()) {
                dir = new File(System.getProperty("user.dir"), "posts/" + folderName);
            }

            if (!dir.exists() || !dir.isDirectory()) {
                System.out.println("⚠️ " + folderName + " 포스트 디렉터리를 찾을 수 없습니다.");
                return null;
            }

            File[] files = dir.listFiles((d, name) ->
                    name.endsWith(".md") && !name.contains("-guide-")
            );

            if (files == null || files.length == 0) {
                System.out.println("ℹ️ " + dir.getPath() + " 내에 큐레이션 글이 아직 없습니다.");
                return null;
            }

            Arrays.sort(files, (f1, f2) -> f2.getName().compareTo(f1.getName()));

            // [핵심 개선] 롱테일 키워드(예: "best healthy keyboard under 1000")를 단어 단위로 쪼갬
            String[] tokens = theme.toLowerCase().split("[^a-z0-9가-힣]+");
            List<String> coreWords = new ArrayList<>();
            for (String t : tokens) {
                // 불용어 제외 및 유의미한 길이(2글자 이상)의 핵심어만 추출
                if (t.length() >= 3 && !t.matches("best|top|under|guide|tips|solve|2026|how|the|and|for")) {
                    coreWords.add(t);
                }
            }

            for (File file : files) {
                String cleanFileName = file.getName().toLowerCase().replaceAll("[^a-z0-9가-힣]", "");

                // 파일명이 추출한 핵심 단어 중 하나라도 포함하고 있는지 검사 (예: "keyboard" 포함 여부)
                for (String word : coreWords) {
                    if (cleanFileName.contains(word)) {
                        String slug = file.getName().substring(0, file.getName().lastIndexOf(".md"));
                        String matchedUrl = "/posts/" + folderName + "/" + slug + "/";
                        System.out.println("🎯 매칭 성공 (핵심어 '" + word + "'): " + file.getName());
                        return matchedUrl;
                    }
                }
            }

            System.out.println("ℹ️ '" + theme + "'에 매칭되는 큐레이션 글이 없어 카테고리로 안내합니다.");

        } catch (Exception e) {
            System.out.println("❌ 큐레이션 포스트 탐색 에러: " + e.getMessage());
        }

        return null;
    }

    /**
     * posts 폴더를 직접 스캔하여 해당 테마와 일치하는 가장 최신의 기존 큐레이션 포스트 URL을 반환
     */
    private static String findLatestCurationPostUrl(String folderName, String theme) {
        try {
            File dir = new File("posts/" + folderName);
            if (!dir.exists() || !dir.isDirectory()) {
                return "/posts/" + folderName + "/";
            }

            String safeTheme = theme.toLowerCase().replaceAll("[^a-z0-9가-힣]", "");

            // 1. 해당 테마 단어가 포함되어 있고, 가이드(-guide-)가 아닌 큐레이션 파일만 필터링
            File[] matchingFiles = dir.listFiles((d, name) -> {
                String lower = name.toLowerCase();
                String cleanName = lower.replaceAll("[^a-z0-9가-힣]", "");
                return name.endsWith(".md") && !name.contains("-guide-") && cleanName.contains(safeTheme);
            });

            if (matchingFiles != null && matchingFiles.length > 0) {
                // 파일명이 'yyyy-MM-dd-...' 형식이므로 역순 정렬 시 가장 최근 날짜 파일이 맨 앞으로 옴
                Arrays.sort(matchingFiles, (f1, f2) -> f2.getName().compareTo(f1.getName()));

                String latestFileName = matchingFiles[0].getName();
                // 확장자 .md 제거하여 포스트 슬러그 생성
                String slug = latestFileName.substring(0, latestFileName.lastIndexOf(".md"));

                // 정적 사이트 제너레이터(Hugo, Jekyll 등)의 퍼머링크 구조에 맞춤 (/posts/폴더명/슬러그/)
                return "/posts/" + folderName + "/" + slug + "/";
            }
        } catch (Exception e) {
            System.out.println("⚠️ 기존 큐레이션 포스트 탐색 실패: " + e.getMessage());
        }

        // 이전 발행 글이 없을 경우 카테고리 목록으로 안전 폴백
        return "/posts/" + folderName + "/";
    }

    /**
     * 기존에 발행된 정보성 가이드(-guide-) 파일명들을 뒤져서
     * 해당 키워드로 이미 작성된 글이 있는지 검사
     */
    private static boolean isKeywordAlreadyPublished(String keyword) {
        String safeName = keyword.toLowerCase().replaceAll("[^a-z0-9가-힣]", "");
        if (safeName.length() < 3) return false;

        String[] checkDirs = {
                "content/posts/korea", "content/posts/global",
                "posts/korea", "posts/global"
        };

        for (String dirPath : checkDirs) {
            File dir = new File(dirPath);
            if (!dir.exists() || !dir.isDirectory()) {
                dir = new File(System.getProperty("user.dir"), dirPath);
            }
            if (dir.exists() && dir.isDirectory()) {
                File[] files = dir.listFiles((d, name) -> name.endsWith(".md") && name.contains("-guide-"));
                if (files != null) {
                    for (File f : files) {
                        String cleanFileName = f.getName().toLowerCase().replaceAll("[^a-z0-9가-힣]", "");
                        if (cleanFileName.contains(safeName)) {
                            return true; // 이미 발행된 키워드
                        }
                    }
                }
            }
        }
        return false;
    }

    // --- [5] 메인 루프 (홀수일: 상품 큐레이션 / 짝수일: 정보성 가이드) ---
    public static void main(String[] args) {
//        CategoryRule[] rules = {
//                new CategoryRule("Air Purifier", "공기청정기", "100000", "filter", "diffuser", "humidifier", "heater"),
//                new CategoryRule("Robot Vacuum Cleaner", "로봇청소기", "150000", "mop", "brush", "dust bag", "battery"),
//                new CategoryRule("Smart Home Security Camera", "홈카메라", "35000", "bracket", "mount", "sd card", "cable"),
//                new CategoryRule("Ergonomic Mechanical Keyboard", "기계식키보드", "50000", "keycap", "switch", "lube", "tester", "wrist rest", "pad", "mat", "organic", "yoga"),
//                new CategoryRule("Automatic Pet Feeder", "자동급식기", "40000", "filter", "bowl", "mat", "desiccant"),
//                new CategoryRule("Portable Power Station", "파워뱅크", "100000", "bag", "cover", "adapter", "cable"),
//                new CategoryRule("Wireless CarPlay Adapter", "무선카플레이", "30000", "cable", "mount", "case")
//        };

        CategoryRule[] rules = {
                // [1] 네이버 클릭 1위 효자 품목: 캠핑/차박/비상용 파워뱅크
                new CategoryRule("Portable Power Station", "캠핑용 인산철 파워뱅크", "100000", "bag", "cover", "adapter", "cable"),
                // [2] 네이버 구매의도 키워드: 차량용 무선 카플레이 / 안드로이드오토
                new CategoryRule("Wireless CarPlay Adapter", "안드로이드오토 무선 카플레이 동글", "30000", "cable", "mount", "case"),
                // [3] 구글 노출 1위 품목: 무선 로봇청소기
                new CategoryRule("Robot Vacuum Cleaner", "올인원 로봇청소기", "150000", "mop", "brush", "dust bag", "battery"),
                // [4] 네이버 특정 모델 유입 품목: 공기청정기
                new CategoryRule("Air Purifier", "원룸 펫 공기청정기", "100000", "filter", "diffuser", "humidifier", "heater"),
                // [5] 파워뱅크와 시너지 나는 고단가 직구/쿠팡 품목: 고출력 GaN 충전기 (대체 투입)
                new CategoryRule("GaN Charger 100W", "접지형 100W 멀티 고속충전기", "30000", "cable", "case"),
                // [6] 차박/캠핑 파워뱅크 연계 품목: 휴대용 모니터 (대체 투입)
                new CategoryRule("Portable Monitor", "캠핑 노트북 듀얼 휴대용 모니터", "100000", "stand", "case", "film"),
                // [7] 기존 유지: 대용량 자동급식기 (네이버 고노출 유지)
                new CategoryRule("Automatic Pet Feeder", "스테인리스 대용량 자동급식기", "40000", "filter", "bowl", "mat", "desiccant")
        };

        try {
            int dayOfYear = LocalDate.now().getDayOfYear();

            // [해결] if-else 공통 상단으로 선언을 올려서 양쪽 블록 모두 참조 가능하게 만듦
            CategoryRule todayRule = rules[dayOfYear % rules.length];

            boolean isInfoDay = (dayOfYear % 2 == 0); // 짝수일: 정보성 / 홀수일: 큐레이션
            //isInfoDay = true;
            if (isInfoDay) {
                // ==========================================
                // [정보성 문제 해결 가이드 발행]
                // ==========================================
                DayOfWeek dayOfWeek = LocalDate.now().getDayOfWeek();
                boolean isSearchConsoleDay = (dayOfWeek == DayOfWeek.TUESDAY || dayOfWeek == DayOfWeek.SATURDAY);

                String globalKeyword = null;

                if (isSearchConsoleDay) {
                    System.out.println("🎯 [오늘은 서치콘솔 기회 키워드 공략일]");
                    List<String> oppKeywords = SearchConsoleKeywordTracker.fetchOpportunityKeywords();

                    for (String kw : oppKeywords) {
                        if (!isKeywordAlreadyPublished(kw)) {
                            globalKeyword = kw;
                            System.out.println("✅ 미발행 서치콘솔 기회 키워드 채택: " + globalKeyword);
                            break;
                        } else {
                            System.out.println("⏩ 이미 발행된 키워드 스킵: " + kw);
                        }
                    }
                }

                // 글로벌 키워드가 없으면 오늘의 영문 룰로 대체
                if (globalKeyword == null) {
                    globalKeyword = todayRule.keyword;
                }

                // 1. 글로벌 정보성 가이드 발행
                String globalReview = generateAiInfoGuide(globalKeyword, false);
                saveInfoGuideMarkdown(globalKeyword, globalReview, "global", false, globalKeyword);

                // 2. 국내(Korea) 정보성 가이드 발행 (네이버 고노출 트래픽 흡수)
                String koreaKeyword = todayRule.keywordKr + " 고장 증상 해결 및 관리 팁";
                String koreaReview = generateAiInfoGuide(koreaKeyword, true);
                saveInfoGuideMarkdown(koreaKeyword, koreaReview, "korea", true, todayRule.keywordKr);

            } else {
                // ==========================================
                // [월/수/금/일/홀수일] 쿠팡 & 알리 큐레이션 글 발행
                // ==========================================
                System.out.println("🛍️ [오늘은 상품 큐레이션 발행일] 테마: " + todayRule.keyword + " / " + todayRule.keywordKr);

                // 1. 글로벌 (알리)
                List<Product> aliProducts = searchAliExpress(todayRule, 5);
                if (!aliProducts.isEmpty()) {
                    String engReview = generateAiReview(todayRule.keyword, aliProducts, false);
                    saveMarkdown(todayRule.keyword, engReview, aliProducts, "global", false);
                }

                // 2. 국내 (쿠팡)
                List<Product> coupangProducts = searchCoupang(todayRule, 5);
                if (!coupangProducts.isEmpty()) {
                    String korReview = generateAiReview(todayRule.keywordKr, coupangProducts, true);
                    saveMarkdown(todayRule.keywordKr, korReview, coupangProducts, "korea", true);
                }
            }

            System.exit(0);

        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
    }
}