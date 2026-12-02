package com.dunerealms.jarvis;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class NativeCommandPolicyTest {
 @Test void noPlayerClaimOrAlternateNativeMutationCanBypassTheKeyFlow(){
  for(String command:new String[]{"/mf claim","/medievalfactions:faction sethome","/f declarewar URT","/power setfixed player 100","/mf power setfixed player 100","/medievalfactions:mf power set player 100","/t new Example","/towny:town set homeblock","/nation set spawn","/ta town Test claim"})assertTrue(NativeCommandPolicy.blocked(command),command);
  for(String command:new String[]{"/mf info URT","/mf info HOME","/mf power","/f list","/town list","/nation info","/clan","/minecraft:me claim"})assertFalse(NativeCommandPolicy.blocked(command),command);
 }
 @Test void legacyPlotWritesUseTheOrganisationKeyFlow(){
  for(String command:new String[]{"/plot claim","/towny:plot group add Example","/PLOT clear","/plot perm reset","/plot trust Player","/plot toggle pvp"})assertTrue(NativeCommandPolicy.blocked(command),command);
  for(String command:new String[]{"/plot","/plot ?","/plot info","/plot list","/towny:plot perm","/plot help"})assertFalse(NativeCommandPolicy.blocked(command),command);
 }
}
