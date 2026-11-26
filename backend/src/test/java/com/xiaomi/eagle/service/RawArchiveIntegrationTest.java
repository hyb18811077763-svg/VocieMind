package com.xiaomi.eagle.service;
import com.xiaomi.eagle.entity.*;
import com.xiaomi.eagle.repository.*;
import com.xiaomi.eagle.controller.DataPipelineController;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.MetricQuery;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:rawtest;DB_CLOSE_DELAY=-1","eagle.seed.enabled=false","spring.jpa.hibernate.ddl-auto=create-drop"})
class RawArchiveIntegrationTest {
 @Autowired CrawlScheduleService schedules; @Autowired CategoryRepository categories; @Autowired ChannelRepository channels;
 @Autowired RecognitionService recognition; @Autowired RawCaptureRepository raws; @Autowired ProductRepository products;
 @Autowired CrawlTaskRepository tasks; @Autowired CrawlBatchRepository batches; @Autowired DataPipelineController api; @Autowired PlatformTransactionManager tx;
 Product product(){Product p=new Product();p.setSku("原文测试商品");p.setTitle("原文测试商品");return products.saveAndFlush(p);}
 Map data(Object response){return (Map)((ApiResponse)response).getData();}
 @Test void preservesOriginalAndFailedRowsAndSeparatesBatchViews(){
  Product p=product();String batch="raw-"+UUID.randomUUID();String source=UUID.randomUUID().toString();
  RawComment good=RawComment.of(source,"  音质不错\n  连接稳定。  ",5,LocalDateTime.now(),false);
  recognition.recognizeBatch(p,Arrays.asList(good,good,RawComment.of("invalid","",8,null,false),RawComment.of("long","字".repeat(4001),3,LocalDateTime.now(),false)),batch);
  var rows=raws.findByBatchNoOrderByIdAsc(batch);assertEquals(4,rows.size());assertEquals(List.of("STORED","DUPLICATE","INVALID","CLEAN_FAILED"),rows.stream().map(RawCapture::getStatus).toList());
  assertEquals(good.content(),rows.get(0).getRawContent());assertEquals("音质不错 连接稳定。",rows.get(0).getCleanedContent());assertNotNull(rows.get(0).getCommentId());
  assertEquals(4L,data(api.records(batch,"raw",null,null,1,20)).get("total"));assertEquals(1L,data(api.records(batch,"cleaned",null,null,1,20)).get("total"));
  assertEquals(1L,data(api.records(batch,"raw","DUPLICATE",null,1,20)).get("total"));assertEquals(0L,data(api.records("another-batch","raw",null,null,1,20)).get("total"));
 }
 @Test void originalSurvivesAnalysisTransactionRollback(){
  Product p=product();String b="rollback-"+UUID.randomUUID();
  new TransactionTemplate(tx).execute(status->{recognition.recognizeBatch(p,List.of(RawComment.of(UUID.randomUUID().toString(),"  原文保留  ",3,LocalDateTime.now(),false)),b);status.setRollbackOnly();return null;});
  var r=raws.findByBatchNoOrderByIdAsc(b).get(0);assertEquals("  原文保留  ",r.getRawContent());assertEquals("WRITE_FAILED",r.getStatus());assertNull(r.getCommentId());assertEquals(0L,data(api.records(b,"cleaned",null,null,1,20)).get("total"));
 }
 @Test void catalogUsesCollectionDateAndUnknownLegacyRawIsNotInvented(){
  Product p=product();CrawlTask t=new CrawlTask();t.setTaskNo("catalog-test");t.setTaskType("COMMENT");t.setPlatform("京东");t.setTargetKey(p.getId().toString());tasks.saveAndFlush(t);
  CrawlBatch b=new CrawlBatch();b.setTaskId(t.getId());b.setBatchNo("catalog-"+UUID.randomUUID());b.setStartedAt(LocalDateTime.of(2026,11,9,23,59));b.setReadCount(10);b.setStoredCount(8);batches.saveAndFlush(b);
  MetricQuery q=new MetricQuery();q.setProductId(p.getId());q.setStartDate(LocalDate.of(2026,11,9));q.setEndDate(LocalDate.of(2026,11,9));var d=data(api.catalog(q,null,1,5));assertEquals(1,d.get("total"));assertEquals(0L,((Map)((List)d.get("records")).get(0)).get("retainedRawCount"));
  q.setStartDate(LocalDate.of(2026,11,10));q.setEndDate(LocalDate.of(2026,11,10));assertEquals(0,data(api.catalog(q,null,1,5)).get("total"));
 }
 @Test void scheduleCategoryScopeIncludesChildrenAndRespectsChannelAndProduct(){
  Channel ch=new Channel();ch.setName("范围渠道");channels.saveAndFlush(ch);
  Category root=new Category();root.setName("范围根");root.setLevel(1);categories.saveAndFlush(root);
  Category child=new Category();child.setName("范围子");child.setLevel(2);child.setParentId(root.getId());categories.saveAndFlush(child);
  Product a=product();a.setCategoryId(child.getId());a.setChannelId(ch.getId());products.saveAndFlush(a);
  Product b=product();b.setCategoryId(root.getId());b.setChannelId(ch.getId());products.saveAndFlush(b);
  Product foreign=product();foreign.setCategoryId(child.getId());products.saveAndFlush(foreign);
  CrawlSchedule s=new CrawlSchedule();s.setName("范围测试");s.setPlatform(ch.getName());s.setCategoryIds(List.of(root.getId()));s.setTargetType("CATEGORY");s.setTargetId(root.getId());
  assertEquals(Set.of(a.getId(),b.getId()),schedules.resolveProducts(s).stream().map(Product::getId).collect(java.util.stream.Collectors.toSet()));
  var saved=schedules.save(s);assertEquals(List.of(root.getId()),schedules.list().stream().filter(x->x.getId().equals(saved.getId())).findFirst().orElseThrow().getCategoryIds());
  s.setTargetType("SKU");s.setTargetId(a.getId());assertEquals(List.of(a.getId()),schedules.resolveProducts(s).stream().map(Product::getId).toList());
  s.setTargetId(foreign.getId());assertThrows(RuntimeException.class,()->schedules.save(s));
 }

}
