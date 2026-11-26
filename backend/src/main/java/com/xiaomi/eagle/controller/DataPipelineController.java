package com.xiaomi.eagle.controller;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.repository.*;
import com.xiaomi.eagle.service.CommentQueryBuilder;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
@RestController @RequestMapping("/api/pipeline") @RequiredArgsConstructor
public class DataPipelineController {
 private final CrawlBatchRepository batches;
 private final RawCaptureRepository rawCaptures;
 private final CrawlTaskRepository tasks;
 private final ProductRepository products;
 private final CategoryRepository categories;
 private final EntityManager em;
 private final CommentQueryBuilder builder;
 private final ChannelRepository channels;
 @GetMapping("/batches")public Object batches(@RequestParam(required=false)Long taskId){return ApiResponse.ok(taskId==null?batches.findAll(org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC,"id")):batches.findByTaskIdOrderByIdDesc(taskId));}
 @GetMapping("/cleaned") @Transactional(readOnly=true)
 public Object cleaned(@ModelAttribute MetricQuery q,@RequestParam(required=false)String keyword,@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="20")int size){
  Map<String,Object> p=builder.newParams();String where=builder.where(q,p)+" and c.cleanedAt is not null";
  if(keyword!=null&&!keyword.isBlank()){where+=" and (c.content like :keyword or c.platformCommentId like :keyword)";p.put("keyword","%"+keyword.trim()+"%");}
  var count=em.createQuery("select count(c) from Comment c where "+where,Long.class);p.forEach(count::setParameter);
  var rows=em.createQuery("select c from Comment c where "+where+" order by c.cleanedAt desc,c.id desc",Comment.class);p.forEach(rows::setParameter);
  int n=Math.max(1,Math.min(size,100));rows.setFirstResult(Math.min(Math.max(page-1,0),100000)*n);rows.setMaxResults(n);
  Map<Long,String> names=new HashMap<>();channels.findAll().forEach(c->names.put(c.getId(),c.getName()));
  List<Map<String,Object>> data=new ArrayList<>();for(Comment c:rows.getResultList()){Map<String,Object> r=new LinkedHashMap<>();r.put("id",c.getId());r.put("sku",c.getSku());r.put("channel",names.get(c.getChannelId()));r.put("content",c.getContent());r.put("publishTime",c.getPublishTime());r.put("cleanedAt",c.getCleanedAt());r.put("sourceId",c.getPlatformCommentId());r.put("batchNo",c.getBatchNo());data.add(r);}
  return ApiResponse.ok(Map.of("records",data,"total",count.getSingleResult(),"note","仅包含实际记录过清洗完成时间的数据；历史未标记数据不伪造为已清洗"));
 }
 @GetMapping("/catalog") @Transactional(readOnly=true)
 public Object catalog(@ModelAttribute MetricQuery q,@RequestParam(required=false)String keyword,@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="5")int size){
  if(q.getStartDate()!=null && q.getEndDate()!=null && q.getStartDate().isAfter(q.getEndDate()))throw new IllegalArgumentException("开始日期不能晚于结束日期");
  Map<Long,com.xiaomi.eagle.entity.CrawlTask> taskMap=new HashMap<>();tasks.findAll().forEach(t->taskMap.put(t.getId(),t));
  Map<Long,com.xiaomi.eagle.entity.Product> productMap=new HashMap<>();products.findAll().forEach(t->productMap.put(t.getId(),t));
  Map<Long,String> catMap=new HashMap<>();categories.findAll().forEach(c->catMap.put(c.getId(),c.getName()));
  Set<Long> catIds=q.getCategoryId()==null?null:new HashSet<>(builder.resolveCategoryIds(q.getCategoryId()));
  List<Map<String,Object>> result=new ArrayList<>();
  for(var b:batches.findAll(org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC,"id"))){
   var t=taskMap.get(b.getTaskId());if(t==null)continue;
   com.xiaomi.eagle.entity.Product product=null;try{product=productMap.get(Long.valueOf(t.getTargetKey()));}catch(Exception ignored){}
   if(q.getChannelId()!=null && (product==null||!q.getChannelId().equals(product.getChannelId())))continue;
   if(q.getProductId()!=null && (product==null||!q.getProductId().equals(product.getId())))continue;
   if(q.getSku()!=null&&!q.getSku().isBlank()&&(product==null||!q.getSku().equals(product.getSku())))continue;
   if(catIds!=null && (product==null||!catIds.contains(product.getCategoryId())))continue;
   if(q.getStartDate()!=null && (b.getStartedAt()==null||b.getStartedAt().isBefore(q.getStartDate().atStartOfDay())))continue;
   if(q.getEndDate()!=null && (b.getStartedAt()==null||!b.getStartedAt().isBefore(q.getEndDate().plusDays(1).atStartOfDay())))continue;
   if(keyword!=null&&!keyword.isBlank()&&!(b.getBatchNo()+" "+t.getTaskNo()).toLowerCase().contains(keyword.trim().toLowerCase()))continue;
   Map<String,Object> r=new LinkedHashMap<>();r.put("id",b.getId());r.put("batchNo",b.getBatchNo());r.put("taskId",t.getId());r.put("taskNo",t.getTaskNo());r.put("sku",product==null?t.getProductTitle():product.getSku());r.put("category",product==null?null:catMap.get(product.getCategoryId()));r.put("channel",t.getPlatform());r.put("capturedAt",b.getStartedAt());r.put("status",b.getStatus());r.put("readCount",b.getReadCount());r.put("storedCount",b.getStoredCount());r.put("retainedRawCount",rawCaptures.countByBatchNo(b.getBatchNo()));result.add(r);
  }
  int n=Math.max(1,Math.min(size,100)),from=Math.min(result.size(),Math.max(0,page-1)*n);
  return ApiResponse.ok(Map.of("records",result.subList(from,Math.min(result.size(),from+n)),"total",result.size()));
 }
 @GetMapping("/records") @Transactional(readOnly=true)
 public Object records(@RequestParam String batchNo,@RequestParam(defaultValue="cleaned")String view,@RequestParam(required=false)String status,@RequestParam(required=false)String keyword,@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="20")int size){
  if(batchNo.isBlank())throw new IllegalArgumentException("请先选择批次");
  if(!Set.of("cleaned","raw").contains(view))throw new IllegalArgumentException("未知数据视图");
  if(status!=null&&!status.isBlank()&&!Set.of("STORED","DUPLICATE","INVALID","CLEAN_FAILED","WRITE_FAILED","PROCESSING").contains(status))throw new IllegalArgumentException("未知处理状态");
  boolean raw="raw".equals(view);String entity=raw?"RawCapture":"Comment",field=raw?"rawContent":"content",idField=raw?"sourceId":"platformCommentId";
  String where="c.batchNo=:batch"+(raw?"":" and c.cleanedAt is not null");Map<String,Object> params=new HashMap<>();params.put("batch",batchNo);
  if(raw&&status!=null&&!status.isBlank()){where+=" and c.status=:status";params.put("status",status);}
  if(keyword!=null&&!keyword.isBlank()){where+=" and (c."+field+" like :keyword or c."+idField+" like :keyword)";params.put("keyword","%"+keyword.trim()+"%");}
  var count=em.createQuery("select count(c) from "+entity+" c where "+where,Long.class);params.forEach(count::setParameter);
  var query=em.createQuery("select c from "+entity+" c where "+where+" order by c.id asc");params.forEach(query::setParameter);
  int n=Math.max(1,Math.min(size,100));query.setFirstResult(Math.max(0,Math.min(page-1,100000))*n);query.setMaxResults(n);
  List<Map<String,Object>> rows=new ArrayList<>();
  Map<String,com.xiaomi.eagle.entity.RawCapture> rawMap=new HashMap<>();if(!raw)rawCaptures.findByBatchNoOrderByIdAsc(batchNo).stream().filter(r->"STORED".equals(r.getStatus())).forEach(r->rawMap.put(r.getSourceId(),r));
  for(Object value:query.getResultList()){
   Map<String,Object> r=new LinkedHashMap<>();
   if(value instanceof com.xiaomi.eagle.entity.RawCapture c){r.put("id",c.getId());r.put("sourceId",c.getSourceId());r.put("content",c.getRawContent());r.put("rawContent",c.getRawContent());r.put("cleanedContent",c.getCleanedContent());r.put("publishTime",c.getPublishTime());r.put("capturedAt",c.getCapturedAt());r.put("cleanedAt",c.getCleanedAt());r.put("status",c.getStatus());r.put("reason",c.getReason());r.put("duplicateSourceId",c.getDuplicateSourceId());r.put("cleaningVersion",c.getCleaningVersion());r.put("rawAvailable",true);}
   else if(value instanceof Comment c){var source=rawMap.get(c.getPlatformCommentId());r.put("id",c.getId());r.put("sourceId",c.getPlatformCommentId());r.put("content",c.getContent());r.put("cleanedContent",c.getContent());r.put("rawContent",source==null?null:source.getRawContent());r.put("publishTime",c.getPublishTime());r.put("capturedAt",source==null?null:source.getCapturedAt());r.put("cleanedAt",c.getCleanedAt());r.put("cleaningVersion",c.getCleaningVersion());r.put("status","STORED");r.put("rawAvailable",source!=null);}
   rows.add(r);
  }
  return ApiResponse.ok(Map.of("records",rows,"total",count.getSingleResult(),"retainedRawCount",rawCaptures.countByBatchNo(batchNo)));
 }

}
