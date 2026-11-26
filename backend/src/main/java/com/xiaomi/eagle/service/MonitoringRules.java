package com.xiaomi.eagle.service;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.Set;
/** Shared business arithmetic, independent of storage and UI. */
public final class MonitoringRules {
 private MonitoringRules() {}
 public record Window(LocalDate start, LocalDate end, LocalDate previousStart, LocalDate previousEnd, int days) {}
 public static Window window(LocalDate start, LocalDate end, int days) {
  if(end==null) end=LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
  if(start==null) start=end.minusDays(Math.max(1,Math.min(days,366))-1);
  long n=ChronoUnit.DAYS.between(start,end)+1;
  if(n<1||n>366) throw new IllegalArgumentException("日期范围应为1至366天");
  return new Window(start,end,start.minusDays(n),start.minusDays(1),(int)n);
 }
 public static Double rate(long n,long total){ return total==0?null:Math.round(n*10000.0/total)/100.0; }
 public static String transition(String old,String next){
  if(next==null) throw new IllegalArgumentException("目标状态不能为空");
  String current="ACK".equals(old)?"PROCESSING":"CLOSED".equals(old)?"RESOLVED":old;
  boolean valid=("NEW".equals(current)&&Set.of("PROCESSING","DISMISSED").contains(next))
    ||("PROCESSING".equals(current)&&Set.of("RESOLVED","DISMISSED").contains(next));
  if(!valid) throw new IllegalArgumentException("不允许从"+current+"变更为"+next);
  return next;
 }
 public record Batch(int read,int validated,int deduplicated,int cleaned,int stored,int failed){}
 public static Batch batch(int read,int invalid,int duplicates,int cleanFailed,int writeFailed){
  if(read<0||invalid<0||duplicates<0||cleanFailed<0||writeFailed<0||invalid+duplicates+cleanFailed+writeFailed>read)
   throw new IllegalArgumentException("批次计数不守恒");
  return new Batch(read,read-invalid,read-invalid-duplicates,read-invalid-duplicates-cleanFailed,
   read-invalid-duplicates-cleanFailed-writeFailed,invalid+cleanFailed+writeFailed);
 }
}
