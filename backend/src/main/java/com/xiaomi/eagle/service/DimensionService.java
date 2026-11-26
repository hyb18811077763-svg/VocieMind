package com.xiaomi.eagle.service;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Brand;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Channel;
import com.xiaomi.eagle.entity.Company;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.repository.AlertRuleRepository;
import com.xiaomi.eagle.repository.BrandRepository;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ChannelRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.CommentTagRepository;
import com.xiaomi.eagle.repository.CompanyRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.TagRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 维表服务：公司 / 品牌 / 品类 / 商品 / 渠道 / 标签维护，含关联校验、无环检查与引用保护。
 */
@Service
@RequiredArgsConstructor
public class DimensionService {

    private final CompanyRepository companyRepository;
    private final BrandRepository brandRepository;
    private final CategoryRepository categoryRepository;
    private final ChannelRepository channelRepository;
    private final ProductRepository productRepository;
    private final TagRepository tagRepository;
    private final CommentRepository commentRepository;
    private final CommentTagRepository commentTagRepository;
    private final AlertRuleRepository alertRuleRepository;
    private final EntityManager entityManager;

    @Transactional(readOnly = true)
    public ViewModels.FilterOptions filterOptions() {
        List<Category> categories = categoryRepository.findAll();
        List<ViewModels.Option> categoryOptions = categories.stream()
                .sorted(Comparator.comparing(Category::getLevel).thenComparing(Category::getId))
                .map(c -> ViewModels.Option.builder()
                        .id(c.getId()).name(c.getName()).level(c.getLevel())
                        .parentId(c.getParentId()).build())
                .toList();
        List<ViewModels.Option> brandOptions = brandRepository.findAll().stream()
                .map(b -> ViewModels.Option.builder().id(b.getId()).name(b.getName()).build()).toList();
        List<ViewModels.Option> channelOptions = channelRepository.findAll().stream()
                .map(c -> ViewModels.Option.builder().id(c.getId()).name(c.getName()).build()).toList();
        Set<String> skus = new LinkedHashSet<>();
        productRepository.findAll().forEach(p -> {
            if (p.getSku() != null && !p.getSku().isBlank()) {
                skus.add(p.getSku());
            }
        });
        List<ViewModels.Option> skuOptions = skus.stream()
                .map(s -> ViewModels.Option.builder().name(s).code(s).build()).toList();
        List<ViewModels.Option> moduleOptions = tagRepository.findByLevelOrderByIdAsc(1).stream()
                .map(t -> ViewModels.Option.builder().id(t.getId()).name(t.getName()).build()).toList();
        List<ViewModels.Option> tagOptions = tagRepository.findAll().stream()
                .sorted(Comparator.comparing(Tag::getLevel).thenComparing(Tag::getId))
                .map(t -> ViewModels.Option.builder().id(t.getId()).name(t.getName()).level(t.getLevel())
                        .parentId(t.getParentId()).build())
                .toList();
        return ViewModels.FilterOptions.builder()
                .categories(categoryOptions)
                .brands(brandOptions)
                .channels(channelOptions)
                .skus(skuOptions)
                .modules(moduleOptions)
                .tags(tagOptions)
                .build();
    }

    @Transactional(readOnly = true)
    public List<Category> categories() {
        return categoryRepository.findAll();
    }

    @Transactional
    public Category saveCategory(Category category) {
        if (!StringUtils.hasText(category.getName())) {
            throw new BusinessException("品类名称不能为空");
        }
        if (category.getLevel() == null || category.getLevel() < 1) {
            throw new BusinessException("品类层级不合法");
        }
        if (category.getParentId() != null) {
            Category parent = categoryRepository.findById(category.getParentId())
                    .orElseThrow(() -> new BusinessException("父品类不存在"));
            assertNoCycle(category.getId(), category.getParentId(), this::categoryParent);
        }
        return categoryRepository.save(category);
    }

    @Transactional
    public void deleteCategory(Long id) {
        if (categoryRepository.countByParentId(id) > 0) {
            throw new BusinessException("存在子品类，禁止直接删除");
        }
        if (productRepository.countByCategoryId(id) > 0 || commentRepository.countByCategoryId(id) > 0) {
            throw new BusinessException("品类已被商品或评论引用，禁止直接删除");
        }
        categoryRepository.deleteById(id);
    }

    @Transactional(readOnly = true)
    public List<Brand> brands() {
        return brandRepository.findAll();
    }

    @Transactional
    public Brand saveBrand(Brand brand) {
        if (!StringUtils.hasText(brand.getName())) {
            throw new BusinessException("品牌名称不能为空");
        }
        if (brand.getCompanyId() != null) {
            companyRepository.findById(brand.getCompanyId())
                    .orElseThrow(() -> new BusinessException("所属公司不存在"));
        }
        return brandRepository.save(brand);
    }

    @Transactional
    public void deleteBrand(Long id) {
        if (productRepository.countByBrandId(id) > 0 || commentRepository.countByBrandId(id) > 0) {
            throw new BusinessException("品牌已被商品或评论引用，禁止直接删除");
        }
        brandRepository.deleteById(id);
    }

    @Transactional(readOnly = true)
    public List<Company> companies() {
        return companyRepository.findAll();
    }

    @Transactional
    public Company saveCompany(Company company) {
        if (!StringUtils.hasText(company.getName())) {
            throw new BusinessException("公司名称不能为空");
        }
        return companyRepository.save(company);
    }

    @Transactional
    public void deleteCompany(Long id) {
        if (brandRepository.countByCompanyId(id) > 0) {
            throw new BusinessException("公司下仍有品牌，禁止直接删除");
        }
        companyRepository.deleteById(id);
    }

    @Transactional(readOnly = true)
    public List<Channel> channels() {
        return channelRepository.findAll();
    }

    @Transactional
    public Channel saveChannel(Channel channel) {
        if (!StringUtils.hasText(channel.getName())) {
            throw new BusinessException("渠道名称不能为空");
        }
        return channelRepository.save(channel);
    }

    @Transactional
    public void deleteChannel(Long id) {
        if (productRepository.countByChannelId(id) > 0 || commentRepository.countByChannelId(id) > 0) {
            throw new BusinessException("渠道已被商品或评论引用，禁止直接删除");
        }
        channelRepository.deleteById(id);
    }

    @Transactional(readOnly = true)
    public List<Product> products() {
        return productRepository.findAll();
    }

    @Transactional
    public Product saveProduct(Product product) {
        if (!StringUtils.hasText(product.getSku())) {
            throw new BusinessException("商品/SKU 名称不能为空");
        }
        if (product.getBrandId() != null) {
            brandRepository.findById(product.getBrandId()).orElseThrow(() -> new BusinessException("品牌不存在"));
        }
        if (product.getCategoryId() != null) {
            categoryRepository.findById(product.getCategoryId()).orElseThrow(() -> new BusinessException("品类不存在"));
        }
        if (product.getChannelId() != null) {
            channelRepository.findById(product.getChannelId()).orElseThrow(() -> new BusinessException("渠道不存在"));
        }
        return productRepository.save(product);
    }

    @Transactional
    public void deleteProduct(Long id) {
        if (commentRepository.countByProductId(id) > 0) {
            throw new BusinessException("商品已被评论引用，禁止直接删除");
        }
        if (alertRuleRepository.findAll().stream().anyMatch(r -> id.equals(r.getTargetId()))) {
            throw new BusinessException("商品已被预警规则引用，禁止直接删除");
        }
        productRepository.deleteById(id);
    }

    @Transactional(readOnly = true)
    public List<Tag> tags() {
        return tagRepository.findAll();
    }

    @Transactional
    public Tag saveTag(Tag tag) {
        if (!StringUtils.hasText(tag.getName())) {
            throw new BusinessException("标签名称不能为空");
        }
        if (tag.getLevel() == null || tag.getLevel() < 1 || tag.getLevel() > 4) {
            throw new BusinessException("标签层级必须为 1～4");
        }
        if (tag.getParentId() != null) {
            Tag parent = tagRepository.findById(tag.getParentId())
                    .orElseThrow(() -> new BusinessException("父标签不存在"));
            if (tag.getLevel() != parent.getLevel() + 1) {
                throw new BusinessException("标签层级必须为父级层级加一");
            }
            assertNoCycle(tag.getId(), tag.getParentId(), this::tagParent);
        } else if (tag.getLevel() != 1) {
            throw new BusinessException("顶级标签层级必须为 1");
        }
        if (tag.getId() != null) {
            tagRepository.findById(tag.getId()).orElseThrow(() -> new BusinessException("标签不存在"));
            boolean referenced = commentTagRepository.existsByTagId(tag.getId())
                    || tagRepository.countByParentId(tag.getId()) > 0
                    || alertRuleRepository.findAll().stream().anyMatch(r -> tag.getId().equals(r.getTargetId()));
            if (referenced) {
                Object[] orig = (Object[]) entityManager.createNativeQuery(
                                "select parent_id, level, polarity from dim_tag where id = :id")
                        .setParameter("id", tag.getId())
                        .getSingleResult();
                Long oldParent = orig[0] == null ? null : ((Number) orig[0]).longValue();
                Integer oldLevel = orig[1] == null ? null : ((Number) orig[1]).intValue();
                String oldPolarity = orig[2] == null ? null : orig[2].toString();
                boolean lockedChange = notEq(oldParent, tag.getParentId())
                        || notEq(oldLevel, tag.getLevel())
                        || notEq(oldPolarity, tag.getPolarity());
                if (lockedChange) {
                    throw new BusinessException("已被引用的标签不可直接修改父级、层级或极性，仅允许改名称");
                }
            }
        }
        if (!StringUtils.hasText(tag.getPolarity())) {
            tag.setPolarity("NONE");
        }
        return tagRepository.save(tag);
    }

    @Transactional
    public void deleteTag(Long id) {
        if (tagRepository.countByParentId(id) > 0) {
            throw new BusinessException("存在子标签，禁止直接删除");
        }
        if (commentTagRepository.existsByTagId(id)) {
            throw new BusinessException("标签已被评论引用，禁止直接删除");
        }
        if (alertRuleRepository.findAll().stream().anyMatch(r -> id.equals(r.getTargetId()))) {
            throw new BusinessException("标签已被预警规则引用，禁止直接删除");
        }
        tagRepository.deleteById(id);
    }

    @Transactional(readOnly = true)
    public List<ViewModels.TagNode> tagTreeAll() {
        List<Tag> all = tagRepository.findAll();
        List<ViewModels.TagNode> roots = new ArrayList<>();
        for (Tag t : all) {
            if (t.getParentId() == null) {
                roots.add(buildNode(t, all));
            }
        }
        roots.sort(Comparator.comparing(ViewModels.TagNode::getName));
        return roots;
    }

    private ViewModels.TagNode buildNode(Tag t, List<Tag> all) {
        List<ViewModels.TagNode> children = new ArrayList<>();
        for (Tag c : all) {
            if (t.getId().equals(c.getParentId())) {
                children.add(buildNode(c, all));
            }
        }
        return ViewModels.TagNode.builder().name(t.getName()).value(0L).children(children).build();
    }

    private void assertNoCycle(Long id, Long parentId, java.util.function.Function<Long, Long> parentOf) {
        Set<Long> seen = new HashSet<>();
        if (id != null) {
            seen.add(id);
        }
        Long current = parentId;
        int guard = 0;
        while (current != null && guard++ < 32) {
            if (!seen.add(current)) {
                throw new BusinessException("标签或品类层级不能形成循环");
            }
            current = parentOf.apply(current);
        }
    }

    private Long categoryParent(Long id) {
        return categoryRepository.findById(id).map(Category::getParentId).orElse(null);
    }

    private Long tagParent(Long id) {
        return tagRepository.findById(id).map(Tag::getParentId).orElse(null);
    }

    private boolean notEq(Object a, Object b) {
        if (a == null && b == null) {
            return false;
        }
        if (a == null || b == null) {
            return true;
        }
        return !a.equals(b);
    }
}
