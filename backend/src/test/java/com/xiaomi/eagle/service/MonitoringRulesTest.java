package com.xiaomi.eagle.service;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;
class MonitoringRulesTest {
 @Test void usesAdjacentEqualWindows() {
  var w=MonitoringRules.window(LocalDate.of(2026,11,2),LocalDate.of(2026,11,8),7);
  assertEquals(LocalDate.of(2026,10,26),w.previousStart());
  assertEquals(LocalDate.of(2026,11,1),w.previousEnd());
 }
 @Test void rateIsNullWithoutSamples() { assertNull(MonitoringRules.rate(0,0)); assertEquals(1.5,MonitoringRules.rate(18,1200)); }
 @Test void rejectsIllegalAlertTransition() {
  assertThrows(IllegalArgumentException.class,()->MonitoringRules.transition("NEW","RESOLVED"));
  assertEquals("PROCESSING",MonitoringRules.transition("NEW","PROCESSING"));
  assertEquals("RESOLVED",MonitoringRules.transition("ACK","RESOLVED"));
  assertThrows(IllegalArgumentException.class,()->MonitoringRules.transition("RESOLVED","PROCESSING"));
 }
 @Test void duplicatesAreNotFailuresAndCountsConserve() {
  var b=MonitoringRules.batch(10000,300,500,100,20);
  assertEquals(9080,b.stored()); assertEquals(420,b.failed());
  assertThrows(IllegalArgumentException.class,()->MonitoringRules.batch(1,0,2,0,0));
 }
}
