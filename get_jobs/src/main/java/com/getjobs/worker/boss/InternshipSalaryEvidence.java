package com.getjobs.worker.boss;
import org.json.*;
import java.util.regex.*;
public final class InternshipSalaryEvidence {
    private InternshipSalaryEvidence() {}
    public static String normalize(String value){return java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFKC).replaceAll("\\s+","");}
    public static JSONObject resolve(String raw,String surrounding,String jd){
        String salary=normalize(raw),context=normalize(surrounding),body=normalize(jd);
        JSONObject evidence=new JSONObject().put("raw",raw).put("resolved",salary).put("source","薪资原文");
        if(salary.matches("(?is).*(/天|/日|日薪|每天|/月|月薪|[kK千万元]薪).*"))return evidence;
        if(salary.contains("面议")||salary.isBlank())return evidence;
        Matcher number=Pattern.compile("\\d+(?:\\.\\d+)?(?:[-~—–至到]\\d+(?:\\.\\d+)?)?").matcher(salary);
        String amount=number.find()?number.group():"";
        for(String[] candidate:new String[][]{{context,"当前岗位薪资区域"}}){
            String pattern=amount.isEmpty()?"(?:日薪|实习补贴|实习薪资|薪资|薪酬)[：:]?(\\d+(?:[-~—–至到]\\d+)?元?/[天日])": "(?<![0-9.])("+Pattern.quote(amount)+"元?/[天日])";
            Matcher match=Pattern.compile(pattern).matcher(candidate[0]);java.util.Set<String> values=new java.util.LinkedHashSet<>();
            while(match.find())values.add(match.group(1));
            if(values.size()==1)return evidence.put("resolved",values.iterator().next()).put("source",candidate[1]).put("evidence",values.iterator().next());
        }
        return evidence;
    }
}
