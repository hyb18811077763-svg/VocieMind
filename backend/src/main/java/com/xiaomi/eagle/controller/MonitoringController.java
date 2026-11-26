package com.xiaomi.eagle.controller;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.service.MonitoringService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
@RestController @RequestMapping("/api/monitoring") @RequiredArgsConstructor
public class MonitoringController {
 private final MonitoringService service;
 @GetMapping("/workspace") public ApiResponse<Map<String,Object>> workspace(@ModelAttribute MetricQuery q,
 @RequestParam(defaultValue="7")int days,@RequestParam(required=false)String problem,@RequestParam(required=false)String channelIds,
 @RequestParam(required=false)String keyword,@RequestParam(required=false)String issueSearch,@RequestParam(defaultValue="delta")String sort,
 @RequestParam(defaultValue="false")boolean onlyGrowing,@RequestParam(required=false)String evidenceDate,@RequestParam(required=false)String detailSku,@RequestParam(defaultValue="1")int issuePage,@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="20")int size){
 var result=service.workspace(q,days,problem,channelIds,keyword,issueSearch,sort,onlyGrowing,detailSku,evidenceDate,issuePage,page,size);result.remove("allIssues");return ApiResponse.ok(result);
 }
}
