package app.aemu.stub;
import android.content.Intent;
public class BroadcastArgsTest {
  static int bad=0;
  static void t(String v, Class<?>[] ts, String expect){
    boolean fits=AnyUtil.fitsBroadcast(ts); Object[] a=fits?AnyUtil.broadcastArgs(ts,null,"PERM"):null;
    StringBuilder sb=new StringBuilder(); if(a!=null) for(Object o:a){ sb.append(o==null?"null":o instanceof String[]?"[PERM]":o.toString()).append(' ');}
    boolean ok=fits&&sb.toString().trim().equals(expect); if(!ok) bad++;
    System.out.println((ok?" ok   ":" FAIL ")+v+" fits="+fits+" -> "+sb.toString().trim()); }
  public static void main(String[] x){
    t("android-4.1.2_r1", new Class<?>[]{Object.class, Intent.class, String.class, Object.class, int.class, String.class, Object.class, String.class, boolean.class, boolean.class, int.class}, "null null null null 0 null null PERM false false -1");
    t("android-4.2.2_r1", new Class<?>[]{Object.class, Intent.class, String.class, Object.class, int.class, String.class, Object.class, String.class, boolean.class, boolean.class, int.class}, "null null null null 0 null null PERM false false -1");
    t("android-4.3_r2.1", new Class<?>[]{Object.class, Intent.class, String.class, Object.class, int.class, String.class, Object.class, String.class, int.class, boolean.class, boolean.class, int.class}, "null null null null 0 null null PERM -1 false false -1");
    t("android-4.4w_r1", new Class<?>[]{Object.class, Intent.class, String.class, Object.class, int.class, String.class, Object.class, String.class, int.class, boolean.class, boolean.class, int.class}, "null null null null 0 null null PERM -1 false false -1");
    t("android-5.0.0_r1", new Class<?>[]{Object.class, Intent.class, String.class, Object.class, int.class, String.class, Object.class, String.class, int.class, boolean.class, boolean.class, int.class}, "null null null null 0 null null PERM -1 false false -1");
    t("android-5.1.1_r1", new Class<?>[]{Object.class, Intent.class, String.class, Object.class, int.class, String.class, Object.class, String.class, int.class, boolean.class, boolean.class, int.class}, "null null null null 0 null null PERM -1 false false -1");
    t("android-6.0.1_r1", new Class<?>[]{Object.class, Intent.class, String.class, Object.class, int.class, String.class, Object.class, String[].class, int.class, Object.class, boolean.class, boolean.class, int.class}, "null null null null 0 null null [PERM] -1 null false false -1");
    t("android-7.0.0_r1", new Class<?>[]{Object.class, Intent.class, String.class, Object.class, int.class, String.class, Object.class, String[].class, int.class, Object.class, boolean.class, boolean.class, int.class}, "null null null null 0 null null [PERM] -1 null false false -1");
    t("android-7.1.2_r1", new Class<?>[]{Object.class, Intent.class, String.class, Object.class, int.class, String.class, Object.class, String[].class, int.class, Object.class, boolean.class, boolean.class, int.class}, "null null null null 0 null null [PERM] -1 null false false -1");
    System.out.println(bad==0?" OK":" "+bad+" FAILURES"); System.exit(bad==0?0:1); } }
