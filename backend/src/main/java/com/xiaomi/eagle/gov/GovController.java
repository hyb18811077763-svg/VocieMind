package com.xiaomi.eagle.gov;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.security.AdminGuard;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 数据治理：治理记录 + 人工复核。 */
@RestController
@RequestMapping("/api/gov")
public class GovController {

    private final GovReviewRepository reviewRepository;
    private final GovService govService;
    private final AdminGuard adminGuard;

    public GovController(GovReviewRepository reviewRepository, GovService govService, AdminGuard adminGuard) {
        this.reviewRepository = reviewRepository;
        this.govService = govService;
        this.adminGuard = adminGuard;
    }

    @GetMapping("/records")
    public ApiResponse<Map<String, Object>> records(@RequestParam(required = false) String gate,
                                       @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(govService.records(gate, limit));
    }

    @GetMapping("/reviews")
    public ApiResponse<Map<String, Object>> reviews(@RequestParam(required = false) String status,
                                       @RequestParam(defaultValue = "0") int page,
                                       @RequestParam(defaultValue = "20") int size) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100));
        Page<GovReview> result = status == null || status.isBlank()
                ? reviewRepository.findAllByOrderByIdDesc(pageable)
                : reviewRepository.findByStatusOrderByIdDesc(status.trim(), pageable);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (GovReview review : result.getContent()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", review.getId());
            row.put("source", review.getSource());
            row.put("sourceCommentId", review.getSourceCommentId());
            row.put("sku", review.getSku());
            row.put("content", review.getContent());
            row.put("publishTime", review.getPublishTime());
            row.put("riskFlags", review.getRiskFlags());
            row.put("status", review.getStatus());
            row.put("decisionSku", review.getDecisionSku());
            row.put("decidedBy", review.getDecidedBy());
            row.put("decidedAt", review.getDecidedAt());
            row.put("archiveKey", review.getArchiveKey());
            rows.add(row);
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("total", result.getTotalElements());
        map.put("items", rows);
        map.put("pending", reviewRepository.countByStatus(GovReview.PENDING));
        return ApiResponse.ok(map);
    }

    @PostMapping("/reviews/{id}/confirm")
    public ApiResponse<Map<String, Object>> confirm(@PathVariable long id,
                                       @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                       @RequestHeader(value = "X-Operator", required = false) String operator,
                                       @RequestBody Map<String, Object> body) {
        String who = adminGuard.require(token, operator, "治理复核确认");
        return ApiResponse.ok(govService.confirm(id,
                body.get("sku") == null ? null : String.valueOf(body.get("sku")),
                body.get("note") == null ? null : String.valueOf(body.get("note")), who));
    }
}
