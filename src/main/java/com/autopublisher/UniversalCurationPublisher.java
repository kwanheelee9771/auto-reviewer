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
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.stream.Collectors;

public class UniversalCurationPublisher {

    // =========================================================================
    // [애드센스 승인 임시 스위치]
    // true  : 승인 심사 모드 (100% 심층 정보성 가이드 발행 + 제휴 글 내부 링크 숨김)
    // false : 일반 수익화 모드 (홀수일 큐레이션 / 짝수일 정보성 가이드 정상 가동)
    // =========================================================================
    public static final boolean ADSENSE_REVIEW_MODE = true;
    private static final int RETENTION_DAYS = 7; // 최근 7일치 포스트만 유지
    private static final Pattern DATE_PREFIX_PATTERN = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})-.*\\.md$");

    private static final String OPENAI_API_KEY = System.getenv("OPENAI_API_KEY");
    private static final String CP_ACCESS_KEY = System.getenv("COUPANG_ACCESS_KEY") != null ? System.getenv("COUPANG_ACCESS_KEY").trim() : "";
    private static final String CP_SECRET_KEY = System.getenv("COUPANG_SECRET_KEY") != null ? System.getenv("COUPANG_SECRET_KEY").trim() : "";
    private static final String ALI_APP_KEY = System.getenv("ALI_APP_KEY") != null ? System.getenv("ALI_APP_KEY").trim() : "";
    private static final String ALI_APP_SECRET = System.getenv("ALI_APP_SECRET") != null ? System.getenv("ALI_APP_SECRET").trim() : "";
    private static final String ALI_TRACKING_ID = System.getenv("ALI_TRACKING_ID") != null ? System.getenv("ALI_TRACKING_ID").trim() : "";
    private static final String PIXABAY_API_KEY = System.getenv("PIXABAY_API_KEY") != null ? System.getenv("PIXABAY_API_KEY").trim() : "";

    private static final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build();

    static class CategoryRule {
        String keyword;       // 글로벌(영문) 본문/상품 검색어
        String keywordKr;     // 한국(국문) 본문/상품 검색어
        String imageKeyword;  // 픽사베이 이미지 전용 검색어
        String minPriceKrw;
        List<String> excludeWords;

        public CategoryRule(String keyword, String keywordKr, String imageKeyword, String minPriceKrw, String... excludeWords) {
            this.keyword = keyword;
            this.keywordKr = keywordKr;
            this.imageKeyword = imageKeyword;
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

    // --- [0] 7일 경과 큐레이션 삭제 + 가이드 내부 링크(404) 자동 정리 및 승인 후 복구 ---
    public static void cleanupOldPosts(int retentionDays) {
        LocalDate cutoffDate = LocalDate.now().minusDays(retentionDays);
        DateTimeFormatter formatter = DateTimeFormatter.ISO_LOCAL_DATE;
        String[] targetRoots = {"posts", "content/posts"};

        for (String rootName : targetRoots) {
            Path rootPath = Paths.get(rootName);
            if (!Files.exists(rootPath) || !Files.isDirectory(rootPath)) continue;

            // 1. 7일 경과 구버전 큐레이션 파일 삭제 (-guide-는 영구 보존)
            try (Stream<Path> paths = Files.walk(rootPath)) {
                List<Path> filesToDelete = paths
                        .filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".md"))
                        .filter(p -> !p.getFileName().toString().equals("_index.md"))
                        .filter(p -> !p.getFileName().toString().contains("-guide-"))
                        .filter(p -> {
                            Matcher matcher = DATE_PREFIX_PATTERN.matcher(p.getFileName().toString());
                            if (matcher.matches()) {
                                LocalDate fileDate = LocalDate.parse(matcher.group(1), formatter);
                                return fileDate.isBefore(cutoffDate);
                            }
                            return false;
                        })
                        .sorted(Comparator.reverseOrder())
                        .collect(Collectors.toList());

                for (Path file : filesToDelete) {
                    Files.deleteIfExists(file);
                    System.out.println("🧹 [자동 정리] 7일 경과 구버전 큐레이션 삭제: " + file);
                }
            } catch (Exception e) {
                System.out.println("⚠️ 구버전 포스트 정리 중 오류 (" + rootName + "): " + e.getMessage());
            }

            // 2. 남아 있는 정보성 가이드(-guide-) 하단 링크 정리 및 복구
            repairGuideInternalLinks(rootPath);
        }
    }

    private static void repairGuideInternalLinks(Path rootPath) {
        Pattern postLinkPattern = Pattern.compile("\\(/posts/(korea|global)/([^/)]+)/\\)");
        // [수정] it-가전 -> it/가전
        Pattern categoryLinkPattern = Pattern.compile("\\(/categories/(it/가전|tech-gadgets)/\\)");

        try (Stream<Path> paths = Files.walk(rootPath)) {
            List<Path> guideFiles = paths
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> p.getFileName().toString().contains("-guide-"))
                    .collect(Collectors.toList());

            for (Path guideFile : guideFiles) {
                String original = new String(Files.readAllBytes(guideFile), StandardCharsets.UTF_8);
                String updated = original;

                if (ADSENSE_REVIEW_MODE) {
                    // [수정] /categories/it-가전/ -> /categories/it/가전/
                    updated = updated.replaceAll("\\(/posts/korea/[^/)]+/\\)", "(/categories/it/가전/)");
                    updated = updated.replaceAll("\\(/posts/global/[^/)]+/\\)", "(/categories/tech-gadgets/)");
                } else {
                    Matcher mPost = postLinkPattern.matcher(updated);
                    StringBuffer sbPost = new StringBuffer();
                    while (mPost.find()) {
                        String langFolder = mPost.group(1);
                        String slug = mPost.group(2);
                        Path linkedMd = rootPath.resolve(langFolder).resolve(slug + ".md");

                        if (!Files.exists(linkedMd)) {
                            String themeHint = slug.replaceFirst("^\\d{4}-\\d{2}-\\d{2}-", "").replace("-", " ");
                            String replacementUrl = findExactCurationPostUrl(langFolder, themeHint);
                            if (replacementUrl == null) {
                                // [수정] /categories/it-가전/ -> /categories/it/가전/
                                replacementUrl = langFolder.equals("korea") ? "/categories/it/가전/" : "/categories/tech-gadgets/";
                            }
                            mPost.appendReplacement(sbPost, "(" + Matcher.quoteReplacement(replacementUrl) + ")");
                        }
                    }
                    mPost.appendTail(sbPost);
                    updated = sbPost.toString();

                    Matcher mCat = categoryLinkPattern.matcher(updated);
                    if (mCat.find()) {
                        // [수정] it-가전 -> it/가전
                        String langFolder = mCat.group(1).equals("it/가전") ? "korea" : "global";
                        String guideThemeHint = guideFile.getFileName().toString()
                                .replaceFirst("^\\d{4}-\\d{2}-\\d{2}-guide-", "")
                                .replace(".md", "")
                                .replace("-", " ");
                        String latestUrl = findExactCurationPostUrl(langFolder, guideThemeHint);
                        if (latestUrl != null) {
                            updated = mCat.replaceAll("(" + Matcher.quoteReplacement(latestUrl) + ")");
                        }
                    }
                }

                if (!original.equals(updated)) {
                    Files.write(guideFile, updated.getBytes(StandardCharsets.UTF_8));
                    System.out.println("🔗 [링크 갱신 완료] " + guideFile.getFileName());
                }
            }
        } catch (Exception e) {
            System.out.println("⚠️ 가이드 내부 링크 정리 중 오류 (" + rootPath + "): " + e.getMessage());
        }
    }

    // --- [1] 쿠팡 파트너스 API (한국 타겟) ---
    public static List<Product> searchCoupang(CategoryRule rule, int limit) {
        List<Product> list = new ArrayList<>();
        if (CP_ACCESS_KEY.isEmpty() || CP_SECRET_KEY.isEmpty()) return list;

        try {
            String method = "GET";
            String path = "/v2/providers/affiliate_open_api/apis/openapi/products/search";
            String encodedKeyword = java.net.URLEncoder.encode(rule.keywordKr, "UTF-8").replace("+", "%20");

            String queryForHmac = "keyword=" + encodedKeyword + "&limit=" + limit;
            String queryForUrl = "?" + queryForHmac;

            String datetime = ZonedDateTime.now(ZoneId.of("UTC")).format(DateTimeFormatter.ofPattern("yyMMdd'T'HHmmss'Z'"));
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

        String engTitle = "Top 5 Best " + titleTopic + " for Desk Setup (2026 Buyer's Guide)";
        String korTitle = "[광고] 2026 가성비 " + titleTopic + " 추천 Top 5 비교 및 실사용 가이드";

        md.append("title: \"").append(isKorean ? korTitle : engTitle).append("\"\n");
        md.append("date: ").append(dateFormatted).append("\n");
        md.append("categories: [\"").append(isKorean ? "IT/가전" : "Tech Gadgets").append("\"]\n");
        md.append("tags: [\"").append(titleTopic).append(isKorean ? "\", \"추천\", \"리뷰\"]\n" : "\", \"Review\", \"Best Deals\"]\n");
        if (!products.isEmpty() && !products.get(0).imageUrl.isEmpty()) {
            md.append("cover:\n  image: \"").append(products.get(0).imageUrl).append("\"\n");
        }
        md.append("---\n\n");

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

    // --- [3-B] AI 정보성 해결 가이드 작성 (애드센스 통과용 고밀도 스펙/트러블슈팅 강화) ---
    public static String generateAiInfoGuide(String targetKeyword, boolean isKorean, List<String> existingTitles) throws Exception {
        StringBuilder prompt = new StringBuilder();
        String existingListStr = existingTitles.isEmpty() ? "(없음)" : String.join("\n- ", existingTitles);

        if (isKorean) {
            prompt.append("당신은 10년 경력의 IT/테크 실무 엔지니어입니다. 아래 기기/주제와 관련해 독자의 문제를 해결하는 심층 기술 가이드를 마크다운으로 작성하세요.\n\n")
                    .append("기본 제품군: ").append(targetKeyword).append("\n\n")
                    .append("[이미 발행된 글 제목 목록 - 절대 중복 금지]\n- ").append(existingListStr).append("\n\n")
                    .append("[작성 지침]\n")
                    .append("- 위 목록과 주제 및 각도가 겹치지 않는 **완전히 새로운 세부 주제** 1개를 직접 선정할 것 (예: 특정 고장 증상, 규격/수명 비교, 계절별 관리, 호환성 체크리스트, 전기요금/효율 분석 등).\n")
                    .append("- **맨 첫 줄**은 반드시 `# 선정한 구체적인 한국어 제목 (2026)` 형식으로 작성하고, 둘째 줄부터 본문을 시작할 것.\n")
                    .append("- 기준 연도: 반드시 2026년 기준.\n")
                    .append("- 외부 쇼핑몰(쿠팡, 알리 등) 링크나 특정 브랜드 홍보 문구는 절대 넣지 말 것.\n")
                    .append("- 구성: 1. 핵심 원인 및 진단 요약 / 2. 핵심 스펙 및 정상 동작 기준 비교표(Markdown 표 1개 이상 포함) / 3. 단계별 자가 해결 및 최적화 방법(구체적 수치 포함) / 4. 예방 및 장기 관리 팁\n")
                    .append("- 분량: 공백 포함 최소 2,200자 이상\n")
                    .append("- 언어: 100% 자연스러운 한국어");
        } else {
            prompt.append("You are a senior IT hardware engineer. Write an in-depth, unique technical guide in Markdown related to the product category below.\n\n")
                    .append("Base Product Category: ").append(targetKeyword).append("\n\n")
                    .append("[Already Published Titles - DO NOT DUPLICATE]\n- ").append(existingListStr).append("\n\n")
                    .append("[STRICT GUIDELINES]\n")
                    .append("1. Pick ONE completely new, specific sub-topic that does NOT overlap with any title above (e.g., specific error diagnosis, lifespan/spec comparison, seasonal storage, compatibility checklist, efficiency tuning).\n")
                    .append("2. The VERY FIRST LINE must be `# Your Specific Catchy Technical Title (2026)`.\n")
                    .append("3. Include at least one Markdown comparison table with concrete metrics (voltage, wattage, cycles, protocols).\n")
                    .append("4. NO affiliate links or sales pitches. Strictly 2026. Minimum 1,200 words.\n")
                    .append("5. Language: Natural, technical English.");
        }

        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", prompt.toString());

        com.google.gson.JsonArray messages = new com.google.gson.JsonArray();
        messages.add(message);

        JsonObject jsonBody = new JsonObject();
        jsonBody.addProperty("model", "gpt-4o");
        jsonBody.addProperty("temperature", 0.5); // 약간의 다양성 확보를 위해 0.3 -> 0.5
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


    // --- [4-B] 마크다운 파일 저장: 정보성 가이드 ---
    public static void saveInfoGuideMarkdown(String targetKeyword, String content, String folderName, boolean isKorean, String baseTheme, String englishKeyword) throws Exception {
        Date now = new Date();
        String dateFormatted = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX").format(now);
        String fileDatePrefix = new SimpleDateFormat("yyyy-MM-dd").format(now);

        // AI 응답 첫 줄에서 '# 제목' 추출 (없을 경우 기본 제목으로 폴백)
        String title = isKorean
                ? targetKeyword + " 자가 해결 및 관리 가이드 (2026)"
                : "How to Fix & Optimize " + targetKeyword + " (2026 Practical Guide)";
        String bodyContent = content.trim();

        String[] lines = bodyContent.split("\n", 2);
        if (lines.length > 0 && lines[0].startsWith("# ")) {
            title = lines[0].substring(2).replace("\"", "").trim();
            bodyContent = (lines.length > 1) ? lines[1].trim() : "";
        }

        // 파일명(safeName)은 고유 제목 기준으로 생성 (너무 길면 50자로 제한)
        String safeName = title.toLowerCase().replaceAll("[^a-z0-9가-힣]", "-").replaceAll("-+", "-");
        if (safeName.length() > 50) {
            safeName = safeName.substring(0, 50);
        }
        safeName = safeName.replaceAll("^-+|-+$", "");

        // 픽사베이 이미지 최대 2장 다운로드 (파일명 충돌 방지를 위해 folderName 포함)
        List<String> images = downloadPixabayImages(englishKeyword, fileDatePrefix + "-" + folderName + "-" + safeName, 2);

        // 본문의 '## ' 소제목 섹션 끝에 다운로드한 이미지를 1장씩 자동 배치
        String enrichedContent = bodyContent;
        if (!images.isEmpty()) {
            String[] sections = enrichedContent.split("(?=\\n## )");
            StringBuilder sb = new StringBuilder();
            int imgIdx = 0;
            for (int i = 0; i < sections.length; i++) {
                sb.append(sections[i]);
                if ((i == 1 || i == 3) && imgIdx < images.size()) {
                    sb.append("\n\n![")
                            .append(title)
                            .append("](")
                            .append(images.get(imgIdx++))
                            .append(")\n");
                }
            }
            enrichedContent = sb.toString();
        }

        StringBuilder md = new StringBuilder();
        md.append("---\n");
        md.append("title: \"").append(title).append("\"\n");
        md.append("date: ").append(dateFormatted).append("\n");
        md.append("categories: [\"").append(isKorean ? "테크 팁" : "Tech Tips").append("\"]\n");
        md.append("tags: [").append(isKorean ? "\"가이드\", \"해결방법\"" : "\"Guide\", \"Troubleshooting\"").append("]\n");
        if (!images.isEmpty()) {
            md.append("cover:\n  image: \"").append(images.get(0)).append("\"\n");
        }
        md.append("---\n\n");

        // 이미지가 삽입된 enrichedContent 사용
        md.append(enrichedContent).append("\n");

        // 승인 모드가 아닐 때만 하단 구분선(---)과 추천 장비 블록 출력
        if (!ADSENSE_REVIEW_MODE) {
            md.append("\n---\n");
            String exactPostUrl = findExactCurationPostUrl(folderName, baseTheme);

            if (isKorean) {
                md.append("### 📌 함께 보면 좋은 추천 장비 가이드\n\n");
                if (exactPostUrl != null) {
                    md.append("> ").append(baseTheme).append(" 교체나 신규 구매를 고민 중이시라면 실사용 성능이 검증된 인기 모델을 확인해 보세요.\n\n")
                            .append("👉 **[2026 실사용 기준 ").append(baseTheme).append(" 추천 비교 가이드](").append(exactPostUrl).append(")**\n\n");
                } else {
                    md.append("> 가성비와 실사용 평가를 종합한 최신 IT/가전 기기 비교 정보는 아래 카테고리에서 확인하실 수 있습니다.\n\n")
                            .append("👉 **[IT/가전 추천 가이드 전체 모음 보러가기](/categories/it/가전/)**\n\n");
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
        }

        File dir = new File("posts/" + folderName);
        if (!dir.exists()) dir.mkdirs();

        Path filePath = Paths.get("posts/" + folderName, fileDatePrefix + "-guide-" + safeName + ".md");
        Files.write(filePath, md.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("✅ [정보성 가이드 저장 완료] (" + folderName + "): " + filePath.toAbsolutePath());
    }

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

            String[] tokens = theme.toLowerCase().split("[^a-z0-9가-힣]+");
            List<String> coreWords = new ArrayList<>();
            for (String t : tokens) {
                if (t.length() >= 3 && !t.matches("best|top|under|guide|tips|solve|2026|how|the|and|for")) {
                    coreWords.add(t);
                }
            }

            for (File file : files) {
                String cleanFileName = file.getName().toLowerCase().replaceAll("[^a-z0-9가-힣]", "");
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

    private static String findLatestCurationPostUrl(String folderName, String theme) {
        try {
            File dir = new File("posts/" + folderName);
            if (!dir.exists() || !dir.isDirectory()) {
                return "/posts/" + folderName + "/";
            }

            String safeTheme = theme.toLowerCase().replaceAll("[^a-z0-9가-힣]", "");

            File[] matchingFiles = dir.listFiles((d, name) -> {
                String lower = name.toLowerCase();
                String cleanName = lower.replaceAll("[^a-z0-9가-힣]", "");
                return name.endsWith(".md") && !name.contains("-guide-") && cleanName.contains(safeTheme);
            });

            if (matchingFiles != null && matchingFiles.length > 0) {
                Arrays.sort(matchingFiles, (f1, f2) -> f2.getName().compareTo(f1.getName()));
                String latestFileName = matchingFiles[0].getName();
                String slug = latestFileName.substring(0, latestFileName.lastIndexOf(".md"));
                return "/posts/" + folderName + "/" + slug + "/";
            }
        } catch (Exception e) {
            System.out.println("⚠️ 기존 큐레이션 포스트 탐색 실패: " + e.getMessage());
        }

        return "/posts/" + folderName + "/";
    }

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
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    // --- [픽사베이 API] 연관 이미지 검색 후 static/images/에 영구 저장 ---
    // --- [픽사베이 API] 연관 이미지 검색 후 static/images/에 영구 저장 ---
    public static List<String> downloadPixabayImages(String englishKeyword, String filePrefix, int count) {
        List<String> savedPaths = new ArrayList<>();
        if (PIXABAY_API_KEY.isEmpty()) {
            System.out.println("⚠️ [픽사베이 스킵] PIXABAY_API_KEY 환경변수가 비어 있습니다.");
            return savedPaths;
        }

        String userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

        try {
            String encoded = java.net.URLEncoder.encode(englishKeyword, "UTF-8");
            String apiUrl = "https://pixabay.com/api/?key=" + PIXABAY_API_KEY
                    + "&q=" + encoded
                    + "&image_type=photo&orientation=horizontal&safesearch=true&per_page=" + Math.max(count, 3);

            Request request = new Request.Builder()
                    .url(apiUrl)
                    .header("User-Agent", userAgent)
                    .get()
                    .build();

            try (Response response = client.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) {
                    System.out.println("⚠️ [픽사베이 API 오류] HTTP 상태 코드: " + response.code());
                    return savedPaths;
                }

                JsonObject res = JsonParser.parseString(response.body().string()).getAsJsonObject();
                com.google.gson.JsonArray hits = res.getAsJsonArray("hits");
                if (hits == null || hits.size() == 0) {
                    System.out.println("⚠️ [픽사베이 검색 결과 0건] 검색어: " + englishKeyword);
                    return savedPaths;
                }

                File imgDir = new File("static/images");
                if (!imgDir.exists()) imgDir.mkdirs();

                for (int i = 0; i < hits.size() && savedPaths.size() < count; i++) {
                    String imgUrl = hits.get(i).getAsJsonObject().get("webformatURL").getAsString();
                    String fileName = filePrefix + "-" + (i + 1) + ".jpg";
                    Path targetPath = Paths.get("static/images", fileName);

                    Request imgReq = new Request.Builder()
                            .url(imgUrl)
                            .header("User-Agent", userAgent)
                            .get()
                            .build();

                    try (Response imgRes = client.newCall(imgReq).execute()) {
                        if (imgRes.isSuccessful() && imgRes.body() != null) {
                            Files.write(targetPath, imgRes.body().bytes());
                            savedPaths.add("/images/" + fileName);
                            System.out.println("🖼️ [픽사베이 이미지 저장 완료] " + fileName);
                        } else {
                            System.out.println("⚠️ [픽사베이 이미지 다운로드 실패] HTTP " + imgRes.code() + " : " + imgUrl);
                        }
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("⚠️ 픽사베이 이미지 다운로드 에러: " + e.getMessage());
        }
        return savedPaths;
    }

    private static List<String> getExistingGuideTitles(String folderName) {
        List<String> titles = new ArrayList<>();
        String[] checkDirs = {"content/posts/" + folderName, "posts/" + folderName};

        for (String dirPath : checkDirs) {
            File dir = new File(dirPath);
            if (!dir.exists() || !dir.isDirectory()) continue;

            File[] files = dir.listFiles((d, name) -> name.endsWith(".md") && name.contains("-guide-"));
            if (files == null) continue;

            for (File f : files) {
                try {
                    List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
                    for (String line : lines) {
                        if (line.startsWith("title:")) {
                            String t = line.replaceFirst("^title:\\s*", "").replace("\"", "").trim();
                            if (!t.isEmpty() && !titles.contains(t)) {
                                titles.add(t);
                            }
                            break;
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return titles;
    }


    // --- [5] 메인 루프 ---
    public static void main(String[] args) {
        CategoryRule[] rules = {
                new CategoryRule("Portable Power Station", "캠핑용 인산철 파워뱅크", "power bank charging", "100000", "bag", "cover", "adapter", "cable"),
                new CategoryRule("Wireless CarPlay Adapter", "안드로이드오토 무선 카플레이 동글", "car dashboard navigation", "30000", "cable", "mount", "case"),
                new CategoryRule("Robot Vacuum Cleaner", "올인원 로봇청소기", "robot vacuum", "150000", "mop", "brush", "dust bag", "battery"),
                new CategoryRule("Air Purifier", "원룸 펫 공기청정기", "air purifier", "100000", "filter", "diffuser", "humidifier", "heater"),
                new CategoryRule("GaN Charger 100W", "접지형 100W 멀티 고속충전기", "usb charger cable", "30000", "cable", "case"),
                new CategoryRule("Portable Monitor", "캠핑 노트북 듀얼 휴대용 모니터", "laptop external monitor", "100000", "stand", "case", "film"),
                new CategoryRule("Automatic Pet Feeder", "스테인리스 대용량 자동급식기", "cat dog bowl", "40000", "filter", "bowl", "mat", "desiccant")
        };

        try {
            // [1단계] 최근 7일 이내 글만 남기고 구버전/중복 포스트 일괄 삭제 (사이트맵 자동 정리 연동)
            cleanupOldPosts(RETENTION_DAYS);

            int dayOfYear = LocalDate.now().getDayOfYear();
            CategoryRule todayRule = rules[dayOfYear % rules.length];

            // [2단계] 애드센스 승인 모드(true)일 때는 매일 100% 정보성 가이드만 발행
            boolean isInfoDay = ADSENSE_REVIEW_MODE || (dayOfYear % 2 == 0);

            if (isInfoDay) {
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

                if (globalKeyword == null) {
                    globalKeyword = todayRule.keyword;
                }

                List<String> existingGlobalTitles = getExistingGuideTitles("global");
                String globalReview = generateAiInfoGuide(globalKeyword, false, existingGlobalTitles);
                saveInfoGuideMarkdown(globalKeyword, globalReview, "global", false, globalKeyword, todayRule.imageKeyword);

                List<String> existingKoreaTitles = getExistingGuideTitles("korea");
                String koreaReview = generateAiInfoGuide(todayRule.keywordKr, true, existingKoreaTitles);
                saveInfoGuideMarkdown(todayRule.keywordKr, koreaReview, "korea", true, todayRule.keywordKr, todayRule.imageKeyword);

            } else {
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