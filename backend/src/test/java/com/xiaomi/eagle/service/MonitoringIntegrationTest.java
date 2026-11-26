package com.xiaomi.eagle.service;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.entity.*;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:monitoringtest;DB_CLOSE_DELAY=-1","eagle.seed.enabled=false","spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional
class MonitoringIntegrationTest {
 @Autowired RecognitionService recognition;
 @Autowired EntityManager em; @Autowired MonitoringService service; @Autowired AlertCaseService cases;
 @Test void rankingChannelDenominatorAndEvidenceAgree(){
  Channel a=new Channel();a.setName("渠道A");em.persist(a);Channel b=new Channel();b.setName("渠道B");em.persist(b);
  Tag issue=new Tag("运行异响",3,null,null);em.persist(issue);Tag neg=new Tag("运行异响负向评价",4,issue.getId(),"NEGATIVE");em.persist(neg);
  for(int i=0;i<4;i++){Comment c=new Comment();c.setPlatformCommentId("c"+i);c.setContent("使用反馈"+i);c.setSku("空调A");c.setSentiment(i==0?1:-1);c.setChannelId(i==3?b.getId():a.getId());c.setPublishTime(LocalDateTime.of(2026,11,i==2?1:8,12,0));em.persist(c);if(i<3){em.persist(new CommentTag(c.getId(),issue.getId()));em.persist(new CommentTag(c.getId(),neg.getId()));}}
  em.flush();MetricQuery q=new MetricQuery();q.setSku("空调A");q.setStartDate(LocalDate.of(2026,11,2));q.setEndDate(LocalDate.of(2026,11,8));
  var d=service.workspace(q,7,"运行异响",a.getId().toString(),null,null,"delta",false,null,null,1,1,20);
  assertEquals(2,((List<?>)d.get("comments")).size());
  var rows=(List<MonitoringService.Issue>)d.get("issues");assertEquals(2,rows.get(0).cur());assertEquals(1,rows.get(0).prev());
  var channels=(List<MonitoringService.Channel>)d.get("channels");var selected=channels.stream().filter(c->c.id().equals(a.getId())).findFirst().orElseThrow();assertEquals(2,selected.total());assertEquals(100.0,selected.rate());
  var filtered=service.workspace(q,7,"运行异响",a.getId().toString(),null,null,"delta",false,null,"2026-11-07",1,1,20);assertEquals(0,((List<?>)filtered.get("comments")).size());
 }
 @Test void handlingRetainsSnapshotAndAppendsHistory(){
  AlertRecord r=new AlertRecord();r.setDimension("SKU");r.setLevel("HIGH");r.setTargetName("商品A");r.setFactSnapshot("触发时10条");em.persist(r);em.flush();
  assertThrows(RuntimeException.class,()->cases.update(r.getId(),"RESOLVED","张三","张三","尚未处理", r.getVersion()));
 }

 @Test void cleaningPreservesWordsAndCountsInBatchDuplicates(){
  Product p=new Product();p.setSku("测试空调");p.setTitle("测试商品");em.persist(p);
  var raw=RawComment.of("clean-1","  content\t\n test  ",4,LocalDateTime.now(),false);
  var out=recognition.recognizeBatch(p,List.of(raw,raw,RawComment.of("bad","",2,LocalDateTime.now(),false)),"TEST-BATCH");
  assertEquals(1,out.inserted());assertEquals(1,out.duplicated());assertEquals(1,out.invalid());
  Comment c=em.createQuery("select c from Comment c where c.platformCommentId='clean-1'",Comment.class).getSingleResult();
  assertEquals("content test",c.getContent());assertEquals("TEST-BATCH",c.getBatchNo());assertNotNull(c.getCleanedAt());
 }
 @Test void validHandlingAppendsImmutableHistory(){
  AlertRecord r=new AlertRecord();r.setDimension("SKU");r.setLevel("HIGH");r.setFactSnapshot("触发时10条");em.persist(r);em.flush();
  AlertRecord first=cases.update(r.getId(),"PROCESSING","张三","张三","开始核查", r.getVersion());
  cases.update(r.getId(),"RESOLVED","张三","张三","已核实并完成处理", first.getVersion());
  var d=cases.detail(r.getId());assertEquals(2,((List<?>)d.get("history")).size());assertEquals("触发时10条",((AlertRecord)d.get("record")).getFactSnapshot());
 }
}
