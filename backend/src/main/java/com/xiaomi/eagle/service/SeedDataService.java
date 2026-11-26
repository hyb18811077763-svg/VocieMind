package com.xiaomi.eagle.service;

import com.xiaomi.eagle.entity.AlertRule;
import com.xiaomi.eagle.entity.Brand;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Channel;
import com.xiaomi.eagle.entity.Company;
import com.xiaomi.eagle.entity.CrawlTask;
import com.xiaomi.eagle.entity.CrawlSchedule;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.nlp.TagTaxonomy;
import com.xiaomi.eagle.repository.AlertRuleRepository;
import com.xiaomi.eagle.repository.BrandRepository;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ChannelRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.CompanyRepository;
import com.xiaomi.eagle.repository.CrawlScheduleRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 初始化演示数据 —— 从真实评论数据集导入，一次生成维表 / 标签树 / 商品 / 评论 / 预警规则 / 定时抓取配置。
 *
 * <p><b>数据来源</b>：{@code mvp/data/online_shopping_10_cats.csv}（7 万条中文电商评论语料，
 * 字段 {@code cat,label,review}）。评论正文与情感标注全部来自该数据集，
 * 品类直接取自数据集的 {@code cat} 列；品牌 / 商品 / 渠道 / 发表时间由本类按固定随机种子
 * 确定性地补齐，用于支撑平台的多维筛选与日 / 月 / 年历史对比。
 *
 * <p>时间分布刻意做成「近期密集 + 长尾回溯」：约 55% 落在近 30 天，25% 落在 31–180 天，
 * 20% 落在 181–1095 天，因此既能画出近 7 / 30 天的日趋势，也能做年 / 月粒度的历史对比。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "eagle.seed.enabled", havingValue = "true")
public class SeedDataService implements CommandLineRunner {

    /** 数据集里一个「品类 → 商品」的定义。 */
    private record ProdDef(String cat, String sub, String brand, String sku, String title, double price) {
    }

    /** 渠道固定 4 个。 */
    private static final String[] CHANNELS = {"京东", "天猫", "拼多多", "抖音电商"};

    /** 评论正文最大入库长度（与 fact_comment.content 列宽一致）。 */
    private static final int MAX_CONTENT = 4000;

    /**
     * 商品主数据：品类 / 二级品类 / 品牌 / 机型 / 标题 / 价格。
     *
     * <p>品类与数据集 {@code cat} 列一一对应，保证导入的评论能挂到正确的商品上。
     */
    private static final List<ProdDef> PRODUCTS = List.of(
            // ---------- 手机 ----------
            new ProdDef("手机", "旗舰机型", "小米", "小米14", "小米14 骁龙8 Gen3 徕卡光学镜头 官方正品 12GB+256GB", 4499),
            new ProdDef("手机", "旗舰机型", "小米", "小米14 Pro", "小米14 Pro 骁龙8 Gen3 徕卡长焦 官方正品 16GB+512GB", 5999),
            new ProdDef("手机", "中端机型", "小米", "小米13", "小米13 骁龙8 Gen2 徕卡光学镜头 官方正品 12GB+256GB", 3999),
            new ProdDef("手机", "旗舰机型", "vivo", "vivo X100", "vivo X100 蔡司影像 天玑9300 官方正品 16GB+256GB", 3999),
            new ProdDef("手机", "旗舰机型", "vivo", "vivo X100 Pro", "vivo X100 Pro 蔡司APO长焦 天玑9300 官方正品", 5499),
            new ProdDef("手机", "旗舰机型", "OPPO", "OPPO Find X7", "OPPO Find X7 哈苏影像 天玑9300 官方正品 16GB+256GB", 3999),
            new ProdDef("手机", "旗舰机型", "华为", "华为 Mate 60", "华为 Mate 60 麒麟芯片 昆仑玻璃 官方正品 12GB+512GB", 5499),
            new ProdDef("手机", "旗舰机型", "Apple", "iPhone 15 Pro", "Apple iPhone 15 Pro 原封国行 A17 Pro 官方正品", 7999),
            // ---------- 平板 ----------
            new ProdDef("平板", "安卓平板", "小米", "小米平板6 Pro", "小米平板6 Pro 骁龙8 Gen2 12.4英寸 144Hz 官方正品", 3299),
            new ProdDef("平板", "安卓平板", "华为", "华为 MatePad Pro", "华为 MatePad Pro 11英寸 柔光屏 官方正品", 3699),
            new ProdDef("平板", "苹果平板", "Apple", "iPad Air", "Apple iPad Air 11英寸 M2 芯片 官方正品", 4799),
            new ProdDef("平板", "安卓平板", "荣耀", "荣耀平板9", "荣耀平板9 12.1英寸 护眼屏 官方正品 8GB+256GB", 1499),
            // ---------- 计算机 ----------
            new ProdDef("计算机", "轻薄本", "小米", "小米笔记本Air 14", "小米笔记本Air 14 酷睿Ultra 5 2.8K 屏 官方正品", 4499),
            new ProdDef("计算机", "商务本", "联想", "ThinkPad E14", "联想 ThinkPad E14 酷睿i5 14英寸 商务本 官方正品", 4299),
            new ProdDef("计算机", "轻薄本", "华为", "华为 MateBook 14", "华为 MateBook 14 2.8K 触控屏 官方正品", 5299),
            new ProdDef("计算机", "轻薄本", "Apple", "MacBook Air M3", "Apple MacBook Air 13英寸 M3 芯片 官方正品", 7999),
            // ---------- 衣服 ----------
            new ProdDef("衣服", "男装", "优衣库", "优衣库U系列T恤", "优衣库 U系列 圆领短袖T恤 男装 官方正品", 99),
            new ProdDef("衣服", "男装", "ZARA", "ZARA亚麻衬衫", "ZARA 亚麻混纺 长袖衬衫 男装 官方正品", 399),
            new ProdDef("衣服", "男装", "海澜之家", "海澜之家商务衬衫", "海澜之家 免烫 商务衬衫 男装 官方正品", 259),
            new ProdDef("衣服", "女装", "李宁", "李宁运动T恤", "李宁 速干 运动短袖T恤 女装 官方正品", 159),
            // ---------- 洗发水 ----------
            new ProdDef("洗发水", "去屑", "海飞丝", "海飞丝去屑洗发露", "海飞丝 去屑洗发露 750ml 官方正品", 59),
            new ProdDef("洗发水", "滋养", "潘婷", "潘婷滋养修护洗发露", "潘婷 滋养修护洗发露 750ml 官方正品", 65),
            new ProdDef("洗发水", "滋养", "飘柔", "飘柔柔顺洗发露", "飘柔 柔顺洗发露 750ml 官方正品", 49),
            new ProdDef("洗发水", "去屑", "霸王", "霸王防脱洗发液", "霸王 防脱洗发液 400ml 官方正品", 68),
            // ---------- 水果 ----------
            new ProdDef("水果", "进口水果", "佳沛", "佳沛阳光金奇异果", "佳沛 Zespri 阳光金奇异果 12个装 官方正品", 89),
            new ProdDef("水果", "国产水果", "丹东草莓", "丹东红颜草莓", "丹东 红颜草莓 现摘现发 500g 官方正品", 69),
            new ProdDef("水果", "进口水果", "佳沃", "佳沃蓝莓", "佳沃 云南蓝莓 125g*4盒 官方正品", 59),
            new ProdDef("水果", "国产水果", "百果园", "海南贵妃芒", "百果园 海南贵妃芒 现摘现发 2.5kg 官方正品", 79),
            // ---------- 热水器 ----------
            new ProdDef("热水器", "电热水器", "美的", "美的电热水器60L", "美的 60L 双管速热 电热水器 官方正品", 1099),
            new ProdDef("热水器", "燃气热水器", "海尔", "海尔燃气热水器", "海尔 16L 恒温 燃气热水器 官方正品", 1599),
            new ProdDef("热水器", "电热水器", "万和", "万和电热水器", "万和 50L 速热 电热水器 官方正品", 799),
            new ProdDef("热水器", "燃气热水器", "林内", "林内燃气热水器", "林内 13L 零冷水 燃气热水器 官方正品", 2699),
            // ---------- 蒙牛 ----------
            new ProdDef("蒙牛", "纯牛奶", "蒙牛", "特仑苏纯牛奶", "蒙牛 特仑苏 纯牛奶 250ml*12 盒装 官方正品", 79),
            new ProdDef("蒙牛", "酸奶", "蒙牛", "纯甄酸奶", "蒙牛 纯甄 常温酸奶 200g*10 官方正品", 59),
            new ProdDef("蒙牛", "纯牛奶", "蒙牛", "每日鲜语鲜牛奶", "蒙牛 每日鲜语 鲜牛奶 250ml*12 官方正品", 99),
            new ProdDef("蒙牛", "酸奶", "蒙牛", "冠益乳酸奶", "蒙牛 冠益乳 发酵乳 100g*10 官方正品", 69),
            // ---------- 书籍 ----------
            new ProdDef("书籍", "文学", "中信出版社", "人类简史", "《人类简史》尤瓦尔·赫拉利 中信出版社 官方正版", 68),
            new ProdDef("书籍", "文学", "人民文学出版社", "活着", "《活着》余华 人民文学出版社 官方正版", 45),
            new ProdDef("书籍", "计算机", "机械工业出版社", "Python编程", "《Python编程：从入门到实践》机械工业出版社 官方正版", 89),
            new ProdDef("书籍", "计算机", "人民邮电出版社", "深度学习", "《深度学习》花书 人民邮电出版社 官方正版", 128),
            // ---------- 酒店 ----------
            new ProdDef("酒店", "经济连锁", "如家", "如家酒店·北京国贸店", "如家酒店 北京国贸店 大床房 官方直营", 329),
            new ProdDef("酒店", "经济连锁", "汉庭", "汉庭酒店·上海南京路店", "汉庭酒店 上海南京路店 双床房 官方直营", 359),
            new ProdDef("酒店", "商务酒店", "亚朵", "亚朵酒店·杭州西湖店", "亚朵酒店 杭州西湖店 高级大床房 官方直营", 529),
            new ProdDef("酒店", "商务酒店", "全季", "全季酒店·深圳科技园店", "全季酒店 深圳科技园店 大床房 官方直营", 459)
    );

    private final CompanyRepository companyRepository;
    private final BrandRepository brandRepository;
    private final CategoryRepository categoryRepository;
    private final ChannelRepository channelRepository;
    private final ProductRepository productRepository;
    private final TagRepository tagRepository;
    private final CommentRepository commentRepository;
    private final AlertRuleRepository alertRuleRepository;
    private final CrawlScheduleRepository crawlScheduleRepository;
    private final com.xiaomi.eagle.repository.CrawlTaskRepository crawlTaskRepository;
    private final RecognitionService recognitionService;
    private final AlertService alertService;

    /** 评论数据集路径（相对启动目录）。 */
    @Value("${eagle.seed.csv-path:data/online_shopping_10_cats.csv}")
    private String csvPath;

    /** 数据集回退路径：Windows 绝对路径，找不到相对路径时兜底。 */
    @Value("${eagle.seed.csv-fallback:G:\\Employment_Project\\小米电商鹰眼监控系统\\mvp\\data\\online_shopping_10_cats.csv}")
    private String csvFallback;

    @Override
    public void run(String... args) {
        if (commentRepository.count() > 0) {
            log.info("检测到已有评论数据，跳过评论初始化");
            seedCrawlTasks(null);
            return;
        }
        long t0 = System.currentTimeMillis();

        Map<String, Category> categories = seedCategories();
        Map<String, Brand> brands = seedBrands();
        Map<String, Channel> channels = seedChannels();
        seedTags();
        List<Product> products = seedProducts(categories, brands, channels);

        Path csv = resolveCsv();
        if (csv == null) {
            log.warn("未找到评论数据集（{} / {}），跳过评论导入", csvPath, csvFallback);
        } else {
            int imported = seedCommentsFromCsv(csv, products);
            log.info("评论导入完成: {} 条，耗时 {} ms", imported, System.currentTimeMillis() - t0);
        }

        seedAlertRules();
        seedCrawlSchedules(products);
        seedCrawlTasks(products);
        // 初始化一次预警扫描，让「预警中心」首屏即有闭环数据
        int alerts = alertService.scan().getCreated();
        log.info("演示数据初始化完成，耗时 {} ms，评论 {} 条，预警 {} 条，商品 {} 个",
                System.currentTimeMillis() - t0, commentRepository.count(), alerts, products.size());
    }

    // ------------------------------------------------------------ 数据集

    /** 按配置路径查找数据集，找不到时用回退路径。 */
    private Path resolveCsv() {
        for (String candidate : new String[]{csvPath, csvFallback}) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            Path p = Paths.get(candidate);
            if (Files.isRegularFile(p)) {
                log.info("使用评论数据集: {}（{} 字节）", p.toAbsolutePath(), p.toFile().length());
                return p;
            }
        }
        return null;
    }

    /**
     * 从数据集导入评论。
     *
     * <p>逐行读取 {@code cat,label,review}，按固定随机种子确定性地分配 商品 / 渠道 / 发表时间，
     * 再按商品分组走与线上抓取完全一致的识别链路（去重 → 标准机型 → 情感 → 四级标签 → 索引）。
     */
    private int seedCommentsFromCsv(Path csv, List<Product> products) {
        Map<String, List<Product>> byCat = new LinkedHashMap<>();
        for (Product p : products) {
            Category c = categoryRepository.findById(p.getCategoryId()).orElse(null);
            // 商品挂在二级品类上，二级品类的父级才是数据集的 cat
            String catName = resolveCatName(c);
            if (catName != null) {
                byCat.computeIfAbsent(catName, k -> new ArrayList<>()).add(p);
            }
        }

        // 固定种子，保证每次导入的商品 / 渠道 / 时间分配一致
        Random rnd = new Random(20261108L);
        Map<Long, List<RawComment>> byProduct = new LinkedHashMap<>();
        int rows = 0;
        int skipped = 0;

        CSVFormat format = CSVFormat.DEFAULT.builder()
                .setHeader()
                .setSkipHeaderRecord(true)
                .setIgnoreEmptyLines(false)
                .setTrim(true)
                .build();
        try (Reader reader = Files.newBufferedReader(csv, StandardCharsets.UTF_8);
             CSVParser parser = format.parse(reader)) {
            int idx = 0;
            for (CSVRecord rec : parser) {
                idx++;
                if (rec.size() < 3) {
                    skipped++;
                    continue;
                }
                String cat = stripBom(rec.get(0)).trim();
                String label = stripBom(rec.get(1)).trim();
                String review = stripBom(rec.get(2)).trim();
                if (review.isEmpty() || review.length() < 5) {
                    skipped++;
                    continue;
                }
                // 评论正文列宽 4000，超长语料截断，避免单条打爆列宽导致整批失败
                if (review.length() > MAX_CONTENT) {
                    review = review.substring(0, MAX_CONTENT);
                }
                List<Product> candidates = byCat.get(cat);
                if (candidates == null || candidates.isEmpty()) {
                    skipped++;
                    continue;
                }
                Product product = candidates.get(rnd.nextInt(candidates.size()));
                String sentiment = "1".equals(label) ? "好评" : ("0".equals(label) ? "差评" : "中评");
                // label=1 → 4~5 星；label=0 → 1~2 星
                int score = "好评".equals(sentiment) ? 4 + rnd.nextInt(2) : ("差评".equals(sentiment) ? 1 + rnd.nextInt(2) : 3);
                RawComment raw = new RawComment(
                        "csv-" + idx,
                        review,
                        score,
                        randomPublishTime(rnd),
                        rnd.nextDouble() < 0.12,
                        sentiment);
                byProduct.computeIfAbsent(product.getId(), k -> new ArrayList<>()).add(raw);
                rows++;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("读取评论数据集失败: " + csv, e);
        }

        int imported = 0;
        for (Map.Entry<Long, List<RawComment>> entry : byProduct.entrySet()) {
            Product product = productRepository.findById(entry.getKey()).orElse(null);
            if (product == null) {
                continue;
            }
            imported += recognitionService.recognize(product, entry.getValue()).inserted();
        }
        log.info("数据集读取 {} 行（跳过 {} 行），按商品分组 {} 组", rows, skipped, byProduct.size());
        return imported;
    }

    /** 逐层向上找数据集的品类名（商品挂在二级品类，父级才是 cat）。 */
    private String resolveCatName(Category category) {
        Category cur = category;
        while (cur != null && cur.getParentId() != null) {
            cur = categoryRepository.findById(cur.getParentId()).orElse(null);
        }
        return cur == null ? null : cur.getName();
    }

    /**
     * 确定性地生成发表时间：约 55% 落在近 30 天，25% 落在 31–180 天，20% 落在 181–1095 天。
     *
     * <p>这样既能让日趋势（近 7 / 30 天）有足够样本，也能让月 / 年粒度的历史对比有长尾数据。
     */
    private LocalDateTime randomPublishTime(Random rnd) {
        double r = rnd.nextDouble();
        long offsetDays;
        if (r < 0.55) {
            offsetDays = rnd.nextInt(30);
        } else if (r < 0.80) {
            offsetDays = 30 + rnd.nextInt(150);
        } else {
            offsetDays = 180 + rnd.nextInt(915);
        }
        return LocalDateTime.now()
                .minusDays(offsetDays)
                .minusMinutes(rnd.nextInt(1440))
                .withSecond(0)
                .withNano(0);
    }

    private String stripBom(String s) {
        return s == null ? "" : (s.startsWith("\uFEFF") ? s.substring(1) : s);
    }

    // ------------------------------------------------------------ 维表

    private Map<String, Category> seedCategories() {
        Map<String, Category> byName = new LinkedHashMap<>();
        Map<String, Category> byCat = new LinkedHashMap<>();
        // 先建一级品类（数据集 cat 列）
        Set<String> cats = new LinkedHashSet<>();
        for (ProdDef d : PRODUCTS) {
            cats.add(d.cat());
        }
        for (String cat : cats) {
            Category c = new Category();
            c.setName(cat);
            c.setLevel(1);
            c.setParentId(null);
            byName.put(cat, categoryRepository.save(c));
            byCat.put(cat, byName.get(cat));
        }
        // 再建二级品类
        for (ProdDef d : PRODUCTS) {
            if (byName.containsKey(d.sub())) {
                continue;
            }
            Category c = new Category();
            c.setName(d.sub());
            c.setLevel(2);
            c.setParentId(byCat.get(d.cat()).getId());
            byName.put(d.sub(), categoryRepository.save(c));
        }
        return byName;
    }

    private Map<String, Brand> seedBrands() {
        Map<String, Company> companies = new LinkedHashMap<>();
        Map<String, Brand> brands = new LinkedHashMap<>();
        for (ProdDef d : PRODUCTS) {
            if (brands.containsKey(d.brand())) {
                continue;
            }
            Company company = companies.computeIfAbsent(d.brand(), name -> {
                Company c = new Company();
                c.setName(name);
                return companyRepository.save(c);
            });
            Brand b = new Brand();
            b.setName(d.brand());
            b.setCompanyId(company.getId());
            brands.put(d.brand(), brandRepository.save(b));
        }
        return brands;
    }

    private Map<String, Channel> seedChannels() {
        Map<String, Channel> channels = new LinkedHashMap<>();
        for (String name : CHANNELS) {
            Channel c = new Channel();
            c.setName(name);
            channels.put(name, channelRepository.save(c));
        }
        return channels;
    }

    private void seedTags() {
        Map<String, Long> l1 = new LinkedHashMap<>();
        Map<String, Long> l2 = new LinkedHashMap<>();
        for (TagTaxonomy.L3Def def : TagTaxonomy.DEFS) {
            Long l1Id = l1.computeIfAbsent(def.l1(), k -> tagRepository.save(new Tag(k, 1, null, null)).getId());
            Long l2Id = l2.computeIfAbsent(def.l1() + "|" + def.l2(),
                    k -> tagRepository.save(new Tag(def.l2(), 2, l1Id, null)).getId());
            Tag l3 = tagRepository.save(new Tag(def.l3(), 3, l2Id, null));
            tagRepository.save(new Tag(def.l3() + "正向评价", 4, l3.getId(), "POSITIVE"));
            tagRepository.save(new Tag(def.l3() + "负向评价", 4, l3.getId(), "NEGATIVE"));
        }
    }

    private List<Product> seedProducts(Map<String, Category> categories, Map<String, Brand> brands,
                                        Map<String, Channel> channels) {
        List<Channel> channelList = new ArrayList<>(channels.values());
        List<Product> products = new ArrayList<>();
        int i = 0;
        for (ProdDef d : PRODUCTS) {
            Product p = new Product();
            p.setTitle(d.title());
            p.setSku(d.sku());
            p.setBrandId(brands.get(d.brand()).getId());
            p.setCategoryId(categories.get(d.sub()).getId());
            // 每个商品固定挂一个主渠道，评论层面再随机落到 4 个渠道，保证渠道对比有数据
            p.setChannelId(channelList.get(i % channelList.size()).getId());
            p.setPrice(BigDecimal.valueOf(d.price()));
            p.setStatus("在售");
            p.setCreatedAt(LocalDateTime.now());
            products.add(productRepository.save(p));
            i++;
        }
        return products;
    }

    // ------------------------------------------------------------ 预警规则

    private void seedAlertRules() {
        AlertRule r1 = new AlertRule();
        r1.setName("机型情感指数跌破 60");
        r1.setRuleType("PSI_DROP");
        r1.setThreshold(new BigDecimal("60"));
        r1.setWindowDays(7);
        r1.setDimension("SKU");
        r1.setLevel("HIGH");
        r1.setNotifyChannel("EMAIL");
        r1.setCooldownMinutes(120);
        r1.setEnabled(true);
        r1.setDescription("近 7 天情感指数低于 60，触发质量预警");
        alertRuleRepository.save(r1);

        AlertRule r2 = new AlertRule();
        r2.setName("机型差评率超过 8%");
        r2.setRuleType("NEGATIVE_RATIO");
        r2.setThreshold(new BigDecimal("8"));
        r2.setWindowDays(7);
        r2.setDimension("SKU");
        r2.setLevel("MEDIUM");
        r2.setNotifyChannel("EMAIL");
        r2.setCooldownMinutes(120);
        r2.setEnabled(true);
        r2.setDescription("近 7 天差评率超过 8%，触发质量预警");
        alertRuleRepository.save(r2);

        AlertRule r3 = new AlertRule();
        r3.setName("差评扎堆预警");
        r3.setRuleType("NEGATIVE_BURST");
        r3.setThreshold(new BigDecimal("15"));
        r3.setWindowDays(7);
        r3.setDimension("TAG");
        r3.setLevel("HIGH");
        r3.setNotifyChannel("WECOM");
        r3.setCooldownMinutes(60);
        r3.setEnabled(true);
        r3.setDescription("单个标签近 7 天负向评价超过 15 条，疑似同类问题扎堆");
        alertRuleRepository.save(r3);
    }

    // ------------------------------------------------------------ 采集任务

    /**
     * 补齐采集任务记录。
     *
     * <p>采集任务页与「数据管理」的原始记录口径都依赖这张表；已有评论但没有任务记录时
     * （例如重建库后只补评论），这里补几条不同状态的任务，让页面与口径都有真实数据可看。
     */
    private void seedCrawlTasks(List<Product> products) {
        if (crawlTaskRepository.count() > 0) {
            return;
        }
        List<Product> all = products != null ? products : productRepository.findAll();
        if (all.isEmpty()) {
            return;
        }
        record TaskSpec(String platform, String type, int productIdx, String status,
                        int total, int success, int fail, int daysAgo) {
        }
        List<TaskSpec> specs = List.of(
                new TaskSpec("京东", "COMMENT", 0, "SUCCESS", 320, 300, 20, 6),
                new TaskSpec("天猫", "COMMENT", 3, "SUCCESS", 260, 245, 15, 5),
                new TaskSpec("抖音电商", "COMMENT", 9, "SUCCESS", 180, 172, 8, 4),
                new TaskSpec("拼多多", "COMMENT", 20, "SUCCESS", 140, 133, 7, 3),
                new TaskSpec("京东", "PRODUCT", 1, "SUCCESS", 45, 45, 0, 2),
                new TaskSpec("天猫", "COMMENT", 5, "PENDING", 0, 0, 0, 0),
                new TaskSpec("京东", "COMMENT", 7, "PENDING", 0, 0, 0, 0),
                new TaskSpec("拼多多", "COMMENT", 15, "FAILED", 120, 0, 120, 1));

        for (int i = 0; i < specs.size(); i++) {
            TaskSpec s = specs.get(i);
            Product p = all.get(Math.min(s.productIdx(), all.size() - 1));
            CrawlTask t = new CrawlTask();
            t.setTaskNo(String.format("CT-%s-%03d", LocalDateTime.now().toString().substring(0, 10).replace("-", ""), i + 1));
            t.setTaskType(s.type());
            t.setPlatform(s.platform());
            t.setTargetKey(String.valueOf(p.getId()));
            t.setProductTitle(p.getTitle());
            t.setStatus(s.status());
            t.setTotalCount(s.total());
            t.setSuccessCount(s.success());
            t.setFailCount(s.fail());
            t.setCreatedAt(LocalDateTime.now().minusDays(s.daysAgo()));
            if (!"PENDING".equals(s.status())) {
                t.setStartedAt(t.getCreatedAt().plusMinutes(2));
                t.setFinishedAt(t.getCreatedAt().plusMinutes(5));
            }
            t.setMessage("FAILED".equals(s.status()) ? "代理池连接超时，已按规则重试 3 次" : "抓取完成");
            crawlTaskRepository.save(t);
        }
        log.info("补齐采集任务 {} 条", specs.size());
    }

    // ------------------------------------------------------------ 定时抓取配置

    private void seedCrawlSchedules(List<Product> products) {
        Product xiaomi14 = products.stream().filter(p -> "小米14".equals(p.getSku())).findFirst().orElse(null);
        Product vivoX100 = products.stream().filter(p -> "vivo X100".equals(p.getSku())).findFirst().orElse(null);
        Product book = products.stream().filter(p -> "人类简史".equals(p.getSku())).findFirst().orElse(null);

        CrawlSchedule s1 = new CrawlSchedule();
        s1.setName("我方主销机型评论每日抓取");
        s1.setPlatform("京东");
        s1.setTaskType("COMMENT");
        s1.setTargetType("SKU");
        if (xiaomi14 != null) {
            s1.setTargetId(xiaomi14.getId());
            s1.setTargetName(xiaomi14.getSku());
        }
        s1.setScheduleType("DAILY");
        s1.setRunAt("03:00");
        s1.setMaxPages(20);
        s1.setMaxComments(300);
        s1.setRetryTimes(3);
        s1.setUseProxy(true);
        s1.setEnabled(true);
        s1.setRemark("覆盖主销机型的日常评论巡检，命中差评扎堆时进入预警闭环");
        crawlScheduleRepository.save(s1);

        CrawlSchedule s2 = new CrawlSchedule();
        s2.setName("竞品机型评论每日抓取");
        s2.setPlatform("天猫");
        s2.setTaskType("COMMENT");
        s2.setTargetType("SKU");
        if (vivoX100 != null) {
            s2.setTargetId(vivoX100.getId());
            s2.setTargetName(vivoX100.getSku());
        }
        s2.setScheduleType("DAILY");
        s2.setRunAt("04:00");
        s2.setMaxPages(15);
        s2.setMaxComments(300);
        s2.setRetryTimes(3);
        s2.setUseProxy(true);
        s2.setEnabled(true);
        s2.setRemark("竞品口碑同步，支撑竞品分析页的我方 / 竞品对比");
        crawlScheduleRepository.save(s2);

        CrawlSchedule s3 = new CrawlSchedule();
        s3.setName("图书品类评论每周抓取");
        s3.setPlatform("拼多多");
        s3.setTaskType("COMMENT");
        s3.setTargetType("SKU");
        if (book != null) {
            s3.setTargetId(book.getId());
            s3.setTargetName(book.getSku());
        }
        s3.setScheduleType("WEEKLY");
        s3.setRunAt("05:00");
        s3.setWeekday(1);
        s3.setMaxPages(10);
        s3.setMaxComments(200);
        s3.setRetryTimes(2);
        s3.setUseProxy(true);
        s3.setEnabled(false);
        s3.setRemark("低频品类按周巡检，默认关闭，需要时手动开启");
        crawlScheduleRepository.save(s3);
    }
}
