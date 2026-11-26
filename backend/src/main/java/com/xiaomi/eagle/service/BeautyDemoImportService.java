package com.xiaomi.eagle.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.config.BeautyDemoProperties;
import com.xiaomi.eagle.entity.AlertRule;
import com.xiaomi.eagle.entity.Brand;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Channel;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.CommentTag;
import com.xiaomi.eagle.entity.Company;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.SourceIdMapping;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.repository.AlertRuleRepository;
import com.xiaomi.eagle.repository.BrandRepository;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ChannelRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.CommentTagRepository;
import com.xiaomi.eagle.repository.CompanyRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.SourceIdMappingRepository;
import com.xiaomi.eagle.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 美妆模拟数据适配导入。
 *
 * <p>只做字段适配，不重新清洗、不调用情感识别、标签抽取或 SKU 归一。
 * 映射与首次导入在同一事务中完成；成功才写入已完成的版本记录。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BeautyDemoImportService {

    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    public static final String FILE_RESULTS = "01-results.jsonl";
    public static final String FILE_SNAPSHOT = "维度快照.json";
    public static final String FILE_MANIFEST = "数据清单.json";
    public static final String CHANNEL_OWN = "OWN";
    public static final String CHANNEL_NAME = "内部模拟渠道";
    public static final String PRESET_SKU_SOURCE = "beauty-demo-0-a";
    public static final String PRESET_RULE_NAME = "护肤精华A差评率预警";

    private static final Set<String> SENTIMENTS = Set.of("POSITIVE", "NEUTRAL", "NEGATIVE");

    private final BeautyDemoProperties properties;
    private final ObjectMapper objectMapper;
    private final CompanyRepository companyRepository;
    private final BrandRepository brandRepository;
    private final CategoryRepository categoryRepository;
    private final ChannelRepository channelRepository;
    private final ProductRepository productRepository;
    private final TagRepository tagRepository;
    private final CommentRepository commentRepository;
    private final CommentTagRepository commentTagRepository;
    private final SourceIdMappingRepository mappingRepository;
    private final DatasetVersionRepository datasetVersionRepository;
    private final AlertRuleRepository alertRuleRepository;
    private final com.xiaomi.eagle.search.sync.ReviewSyncService reviewSync;

    /**
     * 启动时调用：同版本完整导入后重启直接跳过；文件或数量变化则明确失败，不清库。
     */
    @Transactional
    public DatasetVersion importIfNeeded() {
        ResourcePack pack = loadPack();
        OptionalCompleted existing = readCompleted();
        if (existing.version != null) {
            if (pack.inputHash.equals(existing.version.getInputHash())
                    && countsMatch(existing.version, pack)) {
                log.info("美妆演示数据集已导入，版本={}，评论={}，跳过重复导入",
                        existing.version.getDatasetVersion(), existing.version.getCommentCount());
                ensurePresetRule();
                return existing.version;
            }
            throw new BusinessException(400,
                    "检测到演示数据文件或数量与已导入版本不一致（已导入哈希 "
                            + existing.version.getInputHash()
                            + "，当前哈希 " + pack.inputHash
                            + "）。不会自动清库，请更换独立数据库或处理后再启动。");
        }
        return doImport(pack);
    }

    /** 供测试直接导入指定资源包（已校验）。 */
    @Transactional
    public DatasetVersion importPack(ResourcePack pack) {
        return doImport(pack);
    }

    /** 仅校验，不落库。失败抛出业务异常。 */
    public void validate(ResourcePack pack) {
        validateSnapshot(pack.snapshot);
        validateComments(pack);
    }

    private DatasetVersion doImport(ResourcePack pack) {
        validate(pack);
        Map<String, Long> ids = persistDimensions(pack.snapshot);
        int comments = persistComments(pack, ids,
                "ds:" + text(pack.manifest, "industry", "美妆") + ":demo");
        DatasetVersion version = new DatasetVersion();
        version.setIndustry(text(pack.manifest, "industry", "美妆"));
        version.setSimulated(true);
        version.setDatasetVersion(text(pack.snapshot, "snapshotVersion", "beauty-demo") + "/" + pack.inputHash.substring(0, 12));
        version.setInputHash(pack.inputHash);
        version.setCommentCount((long) comments);
        version.setProductCount((long) pack.snapshot.path("products").size());
        version.setCategoryCount((long) pack.snapshot.path("categories").size());
        version.setTagCount((long) pack.snapshot.path("tags").size());
        version.setStartDate(pack.startDate);
        version.setEndDate(pack.endDate);
        version.setImportedAt(LocalDateTime.now(SHANGHAI));
        version.setCompleted(true);
        datasetVersionRepository.save(version);
        ensurePresetRule();
        log.info("美妆演示数据导入完成：评论={}，商品={}，品类={}，标签={}，区间={}~{}",
                version.getCommentCount(), version.getProductCount(), version.getCategoryCount(),
                version.getTagCount(), version.getStartDate(), version.getEndDate());
        return version;
    }

    private boolean countsMatch(DatasetVersion v, ResourcePack pack) {
        return eq(v.getCommentCount(), pack.commentCount)
                && eq(v.getProductCount(), (long) pack.snapshot.path("products").size())
                && eq(v.getCategoryCount(), (long) pack.snapshot.path("categories").size())
                && eq(v.getTagCount(), (long) pack.snapshot.path("tags").size());
    }

    private boolean eq(Long a, long b) {
        return a != null && a == b;
    }

    private OptionalCompleted readCompleted() {
        return new OptionalCompleted(datasetVersionRepository.findFirstByCompletedTrueOrderByIdDesc().orElse(null));
    }

    private record OptionalCompleted(DatasetVersion version) {
    }

    // ------------------------------------------------------------------ 资源与哈希

    public ResourcePack loadPack() {
        String dir = properties.getResourceDir();
        try {
            byte[] results = readClasspath(dir + "/" + FILE_RESULTS);
            byte[] snapshot = readClasspath(dir + "/" + FILE_SNAPSHOT);
            byte[] manifest = readClasspath(dir + "/" + FILE_MANIFEST);
            return parsePack(results, snapshot, manifest);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(400, "读取美妆演示数据失败：" + e.getMessage());
        }
    }

    public ResourcePack parsePack(byte[] results, byte[] snapshotBytes, byte[] manifestBytes) {
        try {
            JsonNode snapshot = objectMapper.readTree(snapshotBytes);
            JsonNode manifest = objectMapper.readTree(manifestBytes);
            String hash = sha256(results, snapshotBytes, manifestBytes);
            LocalDate min = null;
            LocalDate max = null;
            int commentCount = 0;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new java.io.ByteArrayInputStream(results), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    JsonNode row = objectMapper.readTree(line);
                    commentCount++;
                    LocalDate day = publishedShanghaiDate(row.path("publishedAt").asText(null));
                    if (day != null) {
                        min = min == null || day.isBefore(min) ? day : min;
                        max = max == null || day.isAfter(max) ? day : max;
                    }
                }
            }
            return new ResourcePack(results, snapshot, manifest, hash, commentCount, min, max);
        } catch (IOException e) {
            throw new BusinessException(400, "解析美妆演示数据失败：" + e.getMessage());
        }
    }

    public record ResourcePack(byte[] results, JsonNode snapshot, JsonNode manifest,
                               String inputHash, int commentCount, LocalDate startDate, LocalDate endDate) {
    }

    private byte[] readClasspath(String path) {
        ClassPathResource resource = new ClassPathResource(path);
        if (!resource.exists()) {
            throw new BusinessException(400, "缺少演示数据文件：" + path);
        }
        try (InputStream in = resource.getInputStream()) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String sha256(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (byte[] part : parts) {
                digest.update(part);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException("无法计算数据集哈希", e);
        }
    }

    // ------------------------------------------------------------------ 校验

    void validateSnapshot(JsonNode snapshot) {
        requireArray(snapshot, "companies");
        requireArray(snapshot, "brands");
        requireArray(snapshot, "categories");
        requireArray(snapshot, "products");
        requireArray(snapshot, "tags");
        Set<String> companies = ids(snapshot, "companies");
        Set<String> brands = ids(snapshot, "brands");
        Set<String> categories = ids(snapshot, "categories");
        Set<String> products = ids(snapshot, "products");
        Map<String, JsonNode> tags = index(snapshot, "tags");
        if (companies.size() != snapshot.path("companies").size()
                || brands.size() != snapshot.path("brands").size()
                || categories.size() != snapshot.path("categories").size()
                || products.size() != snapshot.path("products").size()
                || tags.size() != snapshot.path("tags").size()) {
            throw new BusinessException(400, "维度快照存在重复的来源 ID");
        }
        for (JsonNode brand : snapshot.path("brands")) {
            requireId(brand, "品牌");
            if (!companies.contains(text(brand, "companyId", null))) {
                throw new BusinessException(400, "品牌引用了不存在的公司：" + text(brand, "id", ""));
            }
        }
        Map<String, JsonNode> categoryMap = index(snapshot, "categories");
        for (JsonNode category : snapshot.path("categories")) {
            requireId(category, "品类");
            String parent = text(category, "parentId", null);
            if (parent != null && !categoryMap.containsKey(parent)) {
                throw new BusinessException(400, "品类引用了不存在的父级：" + text(category, "id", ""));
            }
        }
        assertNoCycle(categoryMap, "品类");
        for (JsonNode product : snapshot.path("products")) {
            requireId(product, "商品");
            if (!brands.contains(text(product, "brandId", null))) {
                throw new BusinessException(400, "商品引用了不存在的品牌：" + text(product, "id", ""));
            }
            if (!categories.contains(text(product, "categoryId", null))) {
                throw new BusinessException(400, "商品引用了不存在的品类：" + text(product, "id", ""));
            }
            if (!StringUtils.hasText(text(product, "name", null))) {
                throw new BusinessException(400, "商品缺少名称：" + text(product, "id", ""));
            }
        }
        for (JsonNode tag : snapshot.path("tags")) {
            requireId(tag, "标签");
            String parent = text(tag, "parentId", null);
            if (parent != null && !tags.containsKey(parent)) {
                throw new BusinessException(400, "标签引用了不存在的父级：" + text(tag, "id", ""));
            }
            int level = tag.path("level").asInt(0);
            if (level < 1 || level > 4) {
                throw new BusinessException(400, "标签层级必须为 1～4：" + text(tag, "id", ""));
            }
            if (parent != null) {
                int parentLevel = tags.get(parent).path("level").asInt(0);
                if (level != parentLevel + 1) {
                    throw new BusinessException(400, "标签层级与父级不连续：" + text(tag, "id", ""));
                }
            } else if (level != 1) {
                throw new BusinessException(400, "顶级标签层级必须为 1：" + text(tag, "id", ""));
            }
        }
        assertNoCycle(tags, "标签");
    }

    void validateComments(ResourcePack pack) {
        Set<String> companies = ids(pack.snapshot, "companies");
        Set<String> brands = ids(pack.snapshot, "brands");
        Set<String> categories = ids(pack.snapshot, "categories");
        Set<String> products = ids(pack.snapshot, "products");
        Map<String, JsonNode> tags = index(pack.snapshot, "tags");
        Set<String> commentIds = new HashSet<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new java.io.ByteArrayInputStream(pack.results), StandardCharsets.UTF_8))) {
            String line;
            int row = 0;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                row++;
                JsonNode node = objectMapper.readTree(line);
                String commentId = text(node, "commentId", null);
                if (!StringUtils.hasText(commentId)) {
                    throw new BusinessException(400, "第 " + row + " 条评论缺少 commentId");
                }
                if (!commentIds.add(commentId)) {
                    throw new BusinessException(400, "评论来源 ID 重复：" + commentId);
                }
                if (!StringUtils.hasText(text(node, "contentOriginal", null))) {
                    throw new BusinessException(400, "评论缺少正文：" + commentId);
                }
                String sentiment = text(node, "sentiment", null);
                if (sentiment == null || !SENTIMENTS.contains(sentiment)) {
                    throw new BusinessException(400, "非法情感值：" + sentiment + "，评论 " + commentId);
                }
                if (!brands.contains(text(node, "brandId", null))) {
                    throw new BusinessException(400, "评论引用了不存在的品牌：" + commentId);
                }
                if (!categories.contains(text(node, "categoryId", null))) {
                    throw new BusinessException(400, "评论引用了不存在的品类：" + commentId);
                }
                if (!products.contains(text(node, "skuId", null))) {
                    throw new BusinessException(400, "评论引用了不存在的商品：" + commentId);
                }
                if (publishedShanghaiDate(text(node, "publishedAt", null)) == null) {
                    throw new BusinessException(400, "评论缺少或无法解析 publishedAt：" + commentId);
                }
                for (JsonNode tag : node.path("tags")) {
                    String tagId = text(tag, "tagId", null);
                    if (tagId == null || !tags.containsKey(tagId)) {
                        throw new BusinessException(400, "评论引用了不存在的标签：" + commentId + " / " + tagId);
                    }
                }
            }
            if (row == 0) {
                throw new BusinessException(400, "评论文件为空");
            }
        } catch (IOException e) {
            throw new BusinessException(400, "读取评论文件失败：" + e.getMessage());
        }
    }

    private void requireArray(JsonNode snapshot, String field) {
        if (!snapshot.path(field).isArray() || snapshot.path(field).isEmpty()) {
            throw new BusinessException(400, "维度快照缺少 " + field);
        }
    }

    private void requireId(JsonNode node, String kind) {
        if (!StringUtils.hasText(text(node, "id", null))) {
            throw new BusinessException(400, kind + "缺少来源 ID");
        }
        if (!StringUtils.hasText(text(node, "name", null))) {
            throw new BusinessException(400, kind + "缺少名称：" + text(node, "id", ""));
        }
    }

    private void assertNoCycle(Map<String, JsonNode> nodes, String kind) {
        for (String id : nodes.keySet()) {
            Set<String> seen = new HashSet<>();
            String current = id;
            while (current != null) {
                if (!seen.add(current)) {
                    throw new BusinessException(400, kind + "存在循环引用：" + id);
                }
                current = text(nodes.get(current), "parentId", null);
            }
        }
    }

    // ------------------------------------------------------------------ 落库

    private Map<String, Long> persistDimensions(JsonNode snapshot) {
        Map<String, Long> ids = new HashMap<>();
        for (JsonNode node : snapshot.path("companies")) {
            Company company = new Company();
            company.setName(text(node, "name", ""));
            company.setShortName("DEMO");
            company = companyRepository.save(company);
            map("COMPANY", text(node, "id", ""), company.getId(), ids);
        }
        for (JsonNode node : snapshot.path("brands")) {
            Brand brand = new Brand();
            brand.setName(text(node, "name", ""));
            brand.setCompanyId(ids.get("COMPANY:" + text(node, "companyId", "")));
            brand = brandRepository.save(brand);
            map("BRAND", text(node, "id", ""), brand.getId(), ids);
        }
        // 品类按层级写入，保证父级已存在
        List<JsonNode> categoryList = new ArrayList<>();
        snapshot.path("categories").forEach(categoryList::add);
        categoryList.sort((a, b) -> Integer.compare(a.path("level").asInt(1), b.path("level").asInt(1)));
        for (JsonNode node : categoryList) {
            Category category = new Category();
            category.setName(text(node, "name", ""));
            category.setLevel(node.path("level").asInt(1));
            category.setCode(text(node, "id", null));
            String parent = text(node, "parentId", null);
            if (parent != null) {
                category.setParentId(ids.get("CATEGORY:" + parent));
            }
            category = categoryRepository.save(category);
            map("CATEGORY", text(node, "id", ""), category.getId(), ids);
        }
        Channel channel = new Channel();
        channel.setName(CHANNEL_NAME);
        channel.setCode(CHANNEL_OWN);
        channel = channelRepository.save(channel);
        map("CHANNEL", CHANNEL_OWN, channel.getId(), ids);
        for (JsonNode node : snapshot.path("products")) {
            Product product = new Product();
            String name = text(node, "name", "");
            product.setTitle(name);
            product.setSku(name);
            product.setExternalSkuId(text(node, "id", ""));
            product.setBrandId(ids.get("BRAND:" + text(node, "brandId", "")));
            product.setCategoryId(ids.get("CATEGORY:" + text(node, "categoryId", "")));
            product.setChannelId(ids.get("CHANNEL:" + CHANNEL_OWN));
            product.setPrice(null);
            product.setStatus("ACTIVE".equals(text(node, "status", "ACTIVE")) ? "在售" : text(node, "status", "在售"));
            product.setCreatedAt(LocalDateTime.now(SHANGHAI));
            product = productRepository.save(product);
            map("PRODUCT", text(node, "id", ""), product.getId(), ids);
        }
        List<JsonNode> tagList = new ArrayList<>();
        snapshot.path("tags").forEach(tagList::add);
        tagList.sort((a, b) -> Integer.compare(a.path("level").asInt(1), b.path("level").asInt(1)));
        for (JsonNode node : tagList) {
            String polarity = text(node, "polarity", "NONE");
            if (!StringUtils.hasText(polarity)) {
                polarity = "NONE";
            }
            Tag tag = new Tag(text(node, "name", ""), node.path("level").asInt(1), null, polarity);
            String parent = text(node, "parentId", null);
            if (parent != null) {
                tag.setParentId(ids.get("TAG:" + parent));
            }
            tag = tagRepository.save(tag);
            map("TAG", text(node, "id", ""), tag.getId(), ids);
        }
        return ids;
    }

    private int persistComments(ResourcePack pack, Map<String, Long> ids, String datasetKey) {
        Map<Long, Tag> tagByLocal = new HashMap<>();
        tagRepository.findAll().forEach(t -> tagByLocal.put(t.getId(), t));
        int count = 0;
        List<Comment> batch = new ArrayList<>();
        List<JsonNode> batchNodes = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new java.io.ByteArrayInputStream(pack.results), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node = objectMapper.readTree(line);
                batch.add(toComment(node, ids, tagByLocal));
                batchNodes.add(node);
                if (batch.size() >= 400) {
                    flushComments(batch, batchNodes, ids, datasetKey);
                    count += batch.size();
                    batch.clear();
                    batchNodes.clear();
                }
            }
            if (!batch.isEmpty()) {
                flushComments(batch, batchNodes, ids, datasetKey);
                count += batch.size();
            }
        } catch (IOException e) {
            throw new BusinessException(400, "写入评论失败：" + e.getMessage());
        }
        return count;
    }

    private Comment toComment(JsonNode node, Map<String, Long> ids, Map<Long, Tag> tagByLocal) {
        Comment comment = new Comment();
        String commentId = text(node, "commentId", "");
        comment.setPlatformCommentId(commentId);
        String content = text(node, "contentOriginal", "");
        if (content.length() > 4000) {
            content = content.substring(0, 4000);
        }
        comment.setContent(content);
        comment.setScore(null);
        String sentiment = text(node, "sentiment", "NEUTRAL");
        int score = switch (sentiment) {
            case "POSITIVE" -> 1;
            case "NEGATIVE" -> -1;
            default -> 0;
        };
        comment.setSentiment(score);
        comment.setSentimentLabel(score > 0 ? "好评" : score < 0 ? "差评" : "中评");
        Long productId = ids.get("PRODUCT:" + text(node, "skuId", ""));
        Product product = productId == null ? null : productRepository.findById(productId).orElse(null);
        comment.setSku(product == null ? text(node, "productTitle", text(node, "skuId", "")) : product.getSku());
        comment.setProductId(productId);
        comment.setBrandId(ids.get("BRAND:" + text(node, "brandId", "")));
        comment.setCategoryId(ids.get("CATEGORY:" + text(node, "categoryId", "")));
        comment.setChannelId(ids.get("CHANNEL:" + CHANNEL_OWN));
        comment.setModuleName(firstModuleName(node, ids, tagByLocal));
        comment.setAppended(node.path("isFollowup").asBoolean(false));
        comment.setSource(CHANNEL_NAME);
        comment.setEngine("imported-source");
        comment.setPublishTime(publishedShanghaiDateTime(text(node, "publishedAt", null)));
        comment.setCreatedAt(LocalDateTime.now(SHANGHAI));
        return comment;
    }

    private String firstModuleName(JsonNode node, Map<String, Long> ids, Map<Long, Tag> tagByLocal) {
        for (JsonNode tagNode : node.path("tags")) {
            Long tagId = ids.get("TAG:" + text(tagNode, "tagId", ""));
            Tag current = tagId == null ? null : tagByLocal.get(tagId);
            int guard = 0;
            while (current != null && guard++ < 8) {
                if (current.getLevel() != null && current.getLevel() == 1) {
                    return current.getName();
                }
                current = current.getParentId() == null ? null : tagByLocal.get(current.getParentId());
            }
        }
        return null;
    }

    private void flushComments(List<Comment> batch, List<JsonNode> nodes, Map<String, Long> ids,
                               String datasetKey) {
        List<Comment> saved = commentRepository.saveAll(batch);
        commentRepository.flush();
        List<CommentTag> links = new ArrayList<>();
        for (int i = 0; i < saved.size(); i++) {
            Comment comment = saved.get(i);
            map("COMMENT", comment.getPlatformCommentId(), comment.getId(), ids);
            Set<Long> seen = new HashSet<>();
            for (JsonNode tagNode : nodes.get(i).path("tags")) {
                Long tagId = ids.get("TAG:" + text(tagNode, "tagId", ""));
                if (tagId != null && seen.add(tagId)) {
                    links.add(new CommentTag(comment.getId(), tagId));
                }
            }
        }
        if (!links.isEmpty()) {
            commentTagRepository.saveAll(links);
        if (reviewSync.enabled()) {
            reviewSync.record(saved, datasetKey);
        }
            commentTagRepository.flush();
        }
    }

    private void map(String type, String sourceId, Long localId, Map<String, Long> ids) {
        SourceIdMapping mapping = new SourceIdMapping();
        mapping.setEntityType(type);
        mapping.setSourceId(sourceId);
        mapping.setLocalId(localId);
        mappingRepository.save(mapping);
        ids.put(type + ":" + sourceId, localId);
    }

    private void ensurePresetRule() {
        if (alertRuleRepository.findAll().stream().anyMatch(r -> PRESET_RULE_NAME.equals(r.getName()))) {
            return;
        }
        Long productId = mappingRepository.findByEntityTypeAndSourceId("PRODUCT", PRESET_SKU_SOURCE)
                .map(SourceIdMapping::getLocalId).orElse(null);
        if (productId == null) {
            log.warn("未找到预置规则目标商品 {}", PRESET_SKU_SOURCE);
            return;
        }
        Product product = productRepository.findById(productId).orElse(null);
        AlertRule rule = new AlertRule();
        rule.setName(PRESET_RULE_NAME);
        rule.setRuleType("NEGATIVE_RATIO");
        rule.setThreshold(new BigDecimal("40"));
        rule.setWindowDays(1);
        rule.setMinSample(20);
        rule.setDimension("SKU");
        rule.setTargetId(productId);
        rule.setTargetName(product == null ? "演示护肤精华A" : product.getSku());
        rule.setLevel("HIGH");
        rule.setNotifyChannel("LOCAL");
        rule.setCooldownMinutes(0);
        rule.setEnabled(true);
        rule.setDescription("演示规则：护肤精华A 在指定完整日差评率达到 40% 且样本量不少于 20 时触发。改规则不回改历史事件。");
        rule.setCreatedAt(LocalDateTime.now(SHANGHAI));
        alertRuleRepository.save(rule);
    }

    // ------------------------------------------------------------------ 时间与字段

    static LocalDate publishedShanghaiDate(String publishedAt) {
        LocalDateTime time = publishedShanghaiDateTime(publishedAt);
        return time == null ? null : time.toLocalDate();
    }

    static LocalDateTime publishedShanghaiDateTime(String publishedAt) {
        if (!StringUtils.hasText(publishedAt)) {
            return null;
        }
        try {
            Instant instant = Instant.parse(publishedAt);
            return LocalDateTime.ofInstant(instant, SHANGHAI);
        } catch (Exception ex) {
            try {
                return LocalDateTime.ofInstant(Instant.parse(publishedAt.replace(" ", "T")), SHANGHAI);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    static String text(JsonNode node, String field, String fallback) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        String text = value.asText();
        return StringUtils.hasText(text) && !"null".equals(text) ? text : fallback;
    }

    private Set<String> ids(JsonNode snapshot, String field) {
        Set<String> set = new HashSet<>();
        for (JsonNode node : snapshot.path(field)) {
            String id = text(node, "id", null);
            if (id != null) {
                set.add(id);
            }
        }
        return set;
    }

    private Map<String, JsonNode> index(JsonNode snapshot, String field) {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        for (JsonNode node : snapshot.path(field)) {
            String id = text(node, "id", null);
            if (id != null) {
                map.put(id, node);
            }
        }
        return map;
    }
}
