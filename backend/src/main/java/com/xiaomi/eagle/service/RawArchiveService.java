package com.xiaomi.eagle.service;
import com.xiaomi.eagle.entity.RawCapture;
import com.xiaomi.eagle.repository.RawCaptureRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.*;
import java.util.*;
@Service @RequiredArgsConstructor
public class RawArchiveService {
 private final RawCaptureRepository repository;
 @Transactional(propagation=Propagation.REQUIRES_NEW)
 public List<RawCapture> capture(Long productId,List<RawComment> raws,String batchNo){
  List<RawCapture> rows=new ArrayList<>();
  for(RawComment raw:raws){RawCapture r=new RawCapture();r.setProductId(productId);r.setBatchNo(batchNo);if(raw!=null){r.setSourceId(raw.platformCommentId());r.setRawContent(raw.content());r.setScore(raw.score());r.setPublishTime(raw.publishTime());}else r.setReason("空记录");rows.add(r);}
  return repository.saveAllAndFlush(rows);
 }
 @Transactional(propagation=Propagation.REQUIRES_NEW)
 public void finish(List<RawCapture> rows,boolean committed){
  for(RawCapture r:rows){
   if(!committed && ("STORED".equals(r.getStatus()) || "PROCESSING".equals(r.getStatus()))){r.setStatus("WRITE_FAILED");r.setCommentId(null);r.setReason("处理事务未提交，未入库；采集原文已独立保留");}
  }
  repository.saveAllAndFlush(rows);
 }
}
