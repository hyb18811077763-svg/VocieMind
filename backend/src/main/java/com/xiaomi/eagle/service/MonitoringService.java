package com.xiaomi.eagle.service;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.repository.ChannelRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

/** Full issue ranking, channel comparison and evidence share exactly the same tag membership. */
@Service @RequiredArgsConstructor
public class MonitoringService {
 private final EntityManager em;
 private final CommentQueryBuilder builder;
 private final ChannelRepository channels;
 private final CommentService commentService;
 public record Issue(String sku,Long productId,String problem,long cur,long prev,long delta,Double rate,Double previousRate,Double rateChange,String growth){}
 public record Channel(Long id,String name,long total,long previousTotal,long cur,long prev,long delta,Double rate,Double rateChange){}
 public record Point(String date,String previousDate,Long channelId,String channel,long count,long previousCount,Double rate,Double previousRate){}
 @Transactional(readOnly=true)
 public Map<String,Object> workspace(MetricQuery input,int days,String problem,String channelIds,String keyword,String issueSearch,
   String sort,boolean onlyGrowing,String detailSku,String evidenceDate,int issuePage,int page,int size){
  var w=MonitoringRules.window(input.getStartDate(),input.getEndDate(),days);
  MetricQuery base=new MetricQuery(); base.setCategoryId(input.getCategoryId());base.setBrandId(input.getBrandId());
  base.setProductId(input.getProductId());base.setSku(input.getSku());base.setChannelId(input.getChannelId());
  base.setStartDate(w.previousStart());base.setEndDate(w.end());
  Map<String,Object> params=builder.newParams();String where=builder.where(base,params);
  var query=em.createQuery("select c from Comment c where "+where+" order by c.publishTime desc, c.id desc",Comment.class);
  params.forEach(query::setParameter); List<Comment> all=query.getResultList();
  var hitsQuery=em.createQuery("select distinct c.id,t.name from Comment c,CommentTag ct,Tag t where ct.commentId=c.id and ct.tagId=t.id and t.level=3 and ("+where+") and (exists (select n.id from CommentTag nt,Tag n where nt.commentId=c.id and nt.tagId=n.id and n.parentId=t.id and n.polarity='NEGATIVE') or (c.sentiment=-1 and not exists (select p.id from CommentTag pt,Tag p where pt.commentId=c.id and pt.tagId=p.id and p.parentId=t.id and p.polarity in ('POSITIVE','NEGATIVE'))))",Object[].class);
  params.forEach(hitsQuery::setParameter);
  Map<Long,Set<String>> hits=new HashMap<>();for(Object[] h:hitsQuery.getResultList())hits.computeIfAbsent((Long)h[0],x->new HashSet<>()).add((String)h[1]);
  Map<String,long[]> totals=new HashMap<>();Map<String,long[]> counts=new HashMap<>();Map<String,Comment> sample=new HashMap<>();
  for(Comment c:all){int idx=c.getPublishTime().toLocalDate().isBefore(w.start())?1:0;
   if(c.getSentiment()!=null&&Set.of(-1,0,1).contains(c.getSentiment()))totals.computeIfAbsent(productKey(c),x->new long[2])[idx]++;
   for(String hit:hits.getOrDefault(c.getId(),Set.of())){String key=productKey(c)+"\u0000"+hit;counts.computeIfAbsent(key,x->new long[2])[idx]++;sample.put(key,c);}
  }
  List<Issue> issues=new ArrayList<>();for(var e:counts.entrySet()){
   Comment c=sample.get(e.getKey());String name=e.getKey().substring(e.getKey().indexOf('\u0000')+1);long[] n=e.getValue(),d=totals.getOrDefault(productKey(c),new long[2]);
   Double r=MonitoringRules.rate(n[0],d[0]),pr=MonitoringRules.rate(n[1],d[1]);
   if(onlyGrowing&&n[0]<=n[1])continue;if(issueSearch!=null&&!name.contains(issueSearch.trim())&&!Objects.toString(c.getSku(),"").contains(issueSearch.trim()))continue;
   issues.add(new Issue(c.getSku(),c.getProductId(),name,n[0],n[1],n[0]-n[1],r,pr,difference(r,pr),n[1]==0?(n[0]>0?"新增":"—"):String.format(Locale.ROOT,"%+.1f%%",(n[0]-n[1])*100.0/n[1])));
  }
  Comparator<Issue> order=switch(Objects.toString(sort,"delta")){case "cur"->Comparator.comparingLong(Issue::cur).reversed();case "rate"->Comparator.comparing(Issue::rate,Comparator.nullsLast(Comparator.reverseOrder()));case "rateChange"->Comparator.comparing(Issue::rateChange,Comparator.nullsLast(Comparator.reverseOrder()));default->Comparator.comparingLong(Issue::delta).reversed();};
  issues.sort(order.thenComparing(Issue::sku,Comparator.nullsLast(String::compareTo)).thenComparing(Issue::problem));
  if(detailSku!=null&&!detailSku.isBlank()) all=all.stream().filter(c->detailSku.equals(c.getSku())).toList();
  Map<Long,String> names=new LinkedHashMap<>();channels.findAll().forEach(c->names.put(c.getId(),c.getName()));
  Map<Long,long[]> ch=new LinkedHashMap<>();for(Comment c:all){if(c.getChannelId()==null)continue;long[] n=ch.computeIfAbsent(c.getChannelId(),x->new long[4]);int i=c.getPublishTime().toLocalDate().isBefore(w.start())?1:0;
   if(c.getSentiment()!=null&&Set.of(-1,0,1).contains(c.getSentiment()))n[i]++;
   if(matches(c,hits,problem))n[i+2]++;
  }
  List<Channel> channelRows=new ArrayList<>();for(var e:ch.entrySet()){long[] n=e.getValue();Double r=MonitoringRules.rate(n[2],n[0]),pr=MonitoringRules.rate(n[3],n[1]);channelRows.add(new Channel(e.getKey(),names.getOrDefault(e.getKey(),"未知渠道"),n[0],n[1],n[2],n[3],n[2]-n[3],r,difference(r,pr)));}
  channelRows.sort(Comparator.comparingLong(Channel::delta).reversed());
  Set<Long> selected=new LinkedHashSet<>();if(channelIds!=null&&!channelIds.isBlank())for(String id:channelIds.split(","))selected.add(Long.valueOf(id));
  Map<String,long[]> daily=new HashMap<>();List<Comment> evidence=new ArrayList<>();
  for(Comment c:all){if(!selected.isEmpty()&&!selected.contains(c.getChannelId()))continue;
   LocalDate d=c.getPublishTime().toLocalDate();long[] n=daily.computeIfAbsent(c.getChannelId()+"|"+d,x->new long[2]);
   if(c.getSentiment()!=null&&Set.of(-1,0,1).contains(c.getSentiment()))n[0]++;
   if(matches(c,hits,problem)){n[1]++;if(!d.isBefore(w.start())&&(evidenceDate==null||evidenceDate.isBlank()||d.toString().equals(evidenceDate))&&(keyword==null||keyword.isBlank()||c.getContent().contains(keyword.trim())))evidence.add(c);}
  }
  List<Point> points=new ArrayList<>();for(Channel channel:channelRows){if(!selected.isEmpty()&&!selected.contains(channel.id()))continue;for(int i=0;i<w.days();i++){
   LocalDate d=w.start().plusDays(i),pd=w.previousStart().plusDays(i);long[] n=daily.getOrDefault(channel.id()+"|"+d,new long[2]),pn=daily.getOrDefault(channel.id()+"|"+pd,new long[2]);
   points.add(new Point(d.toString(),pd.toString(),channel.id(),channel.name(),n[1],pn[1],MonitoringRules.rate(n[1],n[0]),MonitoringRules.rate(pn[1],pn[0])));
  }}
  int safeSize=Math.max(1,Math.min(size,100));Map<String,Object> result=new LinkedHashMap<>();
  result.put("window",w);result.put("issues",slice(issues,issuePage,10));result.put("allIssues",issues);result.put("issueTotal",issues.size());result.put("channels",channelRows);result.put("points",points);
  result.put("comments",slice(evidence,page,safeSize).stream().map(commentService::toView).toList());result.put("commentTotal",evidence.size());
  result.put("sentimentBasis","优先使用四级负向标签；无极性标签的历史记录回退整句负面，不能视为维度级模型测评");
  result.put("dataSource","本地MVP结果库（含演示/数据集数据）");return result;
 }
 private boolean matches(Comment c,Map<Long,Set<String>> hits,String p){return p==null||p.isBlank()?c.getSentiment()!=null&&c.getSentiment()<0:hits.getOrDefault(c.getId(),Set.of()).contains(p);}
 private String productKey(Comment c){return c.getSku()!=null&&!c.getSku().isBlank()?"sku:"+c.getSku():"id:"+c.getProductId();}
 private Double difference(Double a,Double b){return a==null||b==null?null:Math.round((a-b)*100.0)/100.0;}
 private <T>List<T> slice(List<T> list,int page,int size){int start=(int)Math.min((long)Math.max(0,page-1)*size,list.size());return list.subList(start,Math.min(start+size,list.size()));}
}
