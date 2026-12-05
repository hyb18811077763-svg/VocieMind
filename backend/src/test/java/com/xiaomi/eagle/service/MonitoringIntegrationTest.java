package com.xiaomi.eagle.service;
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
 @Autowired EntityManager em; @Autowired AlertCaseService cases;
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
