package com.dunerealms.jarvis;
import java.util.*;
/** Native reads remain useful during testing. Mutations go through domain keys. */
final class NativeCommandPolicy {
 private static final Set<String> ROOTS=Set.of("mf","f","faction","factions","power","t","town","towny","townyadmin","ta","n","nation","plot");
 static boolean blocked(String command){
  String[] words=command.trim().toLowerCase(Locale.ROOT).replaceFirst("^/","").split("\\s+");
  String root=words[0].substring(words[0].lastIndexOf(':')+1);if(!ROOTS.contains(root))return false;
  if(words.length==1||Set.of("info","list","members","who","help","here").contains(words[1]))return false;
  if(root.equals("plot")&&words.length==2&&Set.of("?","perm").contains(words[1]))return false;
  if(Set.of("mf","f","faction","factions").contains(root)&&words[1].equals("power")&&words.length==2)return false;
  // Unknown aliases cannot reopen claim or authority writes behind the GUI.
  return true;
 }
 private NativeCommandPolicy(){}
}
