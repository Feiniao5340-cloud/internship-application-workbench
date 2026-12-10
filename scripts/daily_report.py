"""Read-only Beijing-day workbench report. No browser, model or delivery calls."""
import argparse
from contextlib import closing
from collections import Counter
from datetime import date, datetime, timedelta, timezone
import json
from pathlib import Path
import re
import sqlite3

BEIJING = timezone(timedelta(hours=8))
PLATFORMS = {"boss": "BOSS直聘", "shixiseng": "实习僧", "zhilian": "智联招聘"}
FAULT_TYPES = {"round_failed", "retry_failed", "round_expired", "manual_delivery_failed"}


def instant(value):
    if not value:
        return None
    normalized = value.strip()
    if normalized.endswith("Z"):
        normalized = normalized[:-1] + "+00:00"
    # Python 3.9-3.10 fromisoformat only accepts 0, 3, or 6 fractional digits; Java 21 outputs variable precision (up to 9).
    normalized = re.sub(
        r"(\.\d+)",
        lambda m: "." + (m.group(1)[1:7]).ljust(6, "0"),
        normalized,
        count=1,
    )
    parsed = datetime.fromisoformat(normalized)
    if parsed.tzinfo is None:
        raise ValueError("记录时间缺少时区，不能可靠统计")
    return parsed


def reason_text(message):
    if "Timeout" in message or "timeout" in message.lower():
        timeout = re.search(r"Timeout\s+(\d+)ms", message)
        return "岗位页面加载或读取超时" + (f"（{int(timeout[1]) / 1000:g}秒）" if timeout else "")
    text = message.splitlines()[0].strip()
    if "Error {" in text:
        match = re.search(r"message=['\"]?([^\n]+)", message)
        text = match[1].strip(" '\"") if match else "浏览器操作失败，详细原因见本机故障记录"
    text = re.sub(r"[A-Za-z]:[\\/][^\s；，,）)]+", "[本机路径]", text)
    text = re.sub(r"(?:/Users|/home)/[^/\s；，,）)]+(?:/[^\s；，,）)]*)*", "[本机路径]", text)
    return text[:240] or "故障原因未记录，请查看本机日志"


def build_report(database, day, now=None):
    now = now or datetime.now(BEIJING)
    start = datetime.combine(day, datetime.min.time(), BEIJING)
    end = start + timedelta(days=1)
    if day > now.astimezone(BEIJING).date():
        raise ValueError("不能生成未来日期的日报")
    uri = Path(database).resolve().as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True, timeout=10)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("BEGIN")
        rounds = {rid: (platform, json.loads(body)) for rid, platform, at, body in db.execute(
            "SELECT id,platform,started_at,body FROM rounds") if start <= instant(at) < end and platform in PLATFORMS}
        reads = {p: set() for p in PLATFORMS}
        read_occurrences = Counter()
        # Read only status metadata: never include resume, account or job descriptions in the report.
        existing = set()
        actual = set()
        for platform, job, rid, raw in db.execute(
            "SELECT platform,job_id,round_id,body FROM candidates"):
            if rid not in rounds:
                continue
            entry = json.loads(raw)
            already = entry.get("alreadySubmittedOnPlatform", False)
            if already:
                existing.add((platform, job))
            if entry.get("status") == "complete" and not already:
                actual.add((platform, job))
            if platform in PLATFORMS:
                reads[platform].add(job)
                read_occurrences[platform] += 1
        confirmed = {p: set() for p in PLATFORMS}
        uncertain = {p: set() for p in PLATFORMS}
        historical = {p: set() for p in PLATFORMS}
        for platform, job, state, claim_day in db.execute("SELECT platform,job_id,state,day FROM claims WHERE day<=?", (day.isoformat(),)):
            if platform not in PLATFORMS:
                continue
            if claim_day < day.isoformat():
                if state == "confirmed":
                    historical[platform].add(job)
                continue
            if state == "confirmed" and ((platform, job) not in existing or (platform, job) in actual):
                confirmed[platform].add(job)
            elif state in {"in_progress", "uncertain"}:
                uncertain[platform].add(job)
        failures = {}
        retry_success = set()
        retry_started = set()
        quotas = {p: [] for p in PLATFORMS}
        for platform, rid, kind, message, at in db.execute("SELECT platform,round_id,type,message,at FROM events ORDER BY at"):
            if platform not in PLATFORMS or not start <= instant(at) < end:
                continue
            key = (platform, rid)
            if kind in FAULT_TYPES:
                previous = failures.get(key)
                if previous is None or kind == "round_failed":
                    failures[key] = {"round": rid, "time": instant(at).astimezone(BEIJING).strftime("%H:%M:%S"), "reason": reason_text(message)}
            elif kind == "retry_started":
                retry_started.add(key)
            elif kind == "retry_succeeded":
                retry_success.add(key)
            elif kind == "daily_limit":
                quotas[platform].append({"time": instant(at).astimezone(BEIJING).strftime("%H:%M:%S"), "reason": reason_text(message)})
        result = []
        for platform, label in PLATFORMS.items():
            issues = []
            for (p, rid), failure in failures.items():
                if p != platform:
                    continue
                root = re.sub(r"\|retry-\d+$", "", rid)
                number_match = re.search(r"\|retry-(\d+)$", rid)
                number = int(number_match[1]) if number_match else 0
                retry_key = (p, root + "|retry-" + str(number + 1))
                later_success = any(pp == p and rr.startswith(root + "|retry-") and int(rr.rsplit("|retry-",1)[1]) > number for pp, rr in retry_success)
                issue = dict(failure)
                issue["retryResult"] = "重试成功" if later_success else "重试失败" if retry_key in failures else "已安排间隔重试，未见成功记录" if retry_key in retry_started else "未记录自动重试"
                if number:
                    issue["retryResult"] = f"第{number}次重试失败；" + issue["retryResult"]
                issues.append(issue)
            current_rounds = [body for p, body in rounds.values() if p == platform]
            result.append({"platform": platform, "label": label, "searchedJobs": len(reads[platform]),
                "confirmedDeliveries": len(confirmed[platform]),
                "firstTimeDeliveries": len(confirmed[platform] - historical[platform]),
                "repeatDeliveries": len(confirmed[platform] & historical[platform]),
                "historicalStatusOnly": sum(p == platform for p, job in existing - actual),
                "unconfirmedDeliveries": len(uncertain[platform] - confirmed[platform]),
                "cachedJudgments": sum(r.get("cacheHits",0) for r in current_rounds), "exhaustedRounds": sum(bool(r.get("sourceExhausted")) for r in current_rounds),
                "readOccurrences": read_occurrences[platform], "preExcludedOccurrences": sum(r.get("preExcluded", 0) for r in current_rounds),
                "rounds": len(current_rounds), "runningRounds": sum(r.get("state") == "running" for r in current_rounds),
                "faultCount": len(issues), "faults": issues, "dailyLimits": quotas[platform]})
        job_type = "intern"
        end_hour, end_minute = 17, 0
        try:
            row = db.execute("SELECT body FROM documents WHERE platform='_global' AND name='profile'").fetchone()
            if row:
                job_type = json.loads(row[0]).get("jobType") or "intern"
            srow = db.execute("SELECT body FROM documents WHERE platform='_global' AND name='schedule_config'").fetchone()
            if srow:
                et = str(json.loads(srow[0]).get("endTime") or "17:00")
                if ":" in et:
                    end_hour, end_minute = [int(x) for x in et.split(":", 1)]
        except Exception:
            pass
        job_type_label = {"campus_fulltime": "校招全职", "social_fulltime": "社招全职"}.get(job_type, "实习")
        now_bj = now.astimezone(BEIJING)
        return {"date": day.isoformat(), "jobType": job_type, "jobTypeLabel": job_type_label, "generatedAt": now_bj.isoformat(),
            "partial": day == now_bj.date() and (now_bj.hour, now_bj.minute) < (end_hour, end_minute),
            "definitions": {"searchedJobs": "读取过详情的岗位，平台内当日去重；不含仅在列表预过滤的条目", "confirmedDeliveries": "当日实际发送并确认完成的有效投递总数，包含跨日再次投递；仅显示历史已投递状态而当天未发送的不计成功", "firstTimeDeliveries": "有效投递中，本地未记录此前确认投递的岗位数", "repeatDeliveries": "有效投递中，此前日期已有确认投递记录、当天再次实际发送成功的岗位数", "historicalStatusOnly": "当天仅核对到网站历史已投状态，没有当天新增发送证据的岗位数", "faultCount": "失败轮次或单条投递次数；重试再次失败另计一次，同轮重复日志只计一次；当日上限单独说明"},
            "platforms": result, "total": {key: sum(p[key] for p in result) for key in ["searchedJobs", "confirmedDeliveries", "firstTimeDeliveries", "repeatDeliveries", "historicalStatusOnly", "unconfirmedDeliveries", "faultCount"]}}


def markdown(report):
    mode_label = report.get("jobTypeLabel", "实习")
    lines = [f"# 求职投递日报（{mode_label}模式） · {report['date']}（北京时间）", "", "| 平台 | 检索岗位 | 有效投递总数 | 其中首次 | 其中再次 | 待核实投递 | 故障次数 |", "|---|---:|---:|---:|---:|---:|---:|"]
    for p in report["platforms"]:
        lines.append(f"| {p['label']} | {p['searchedJobs']} | {p['confirmedDeliveries']} | {p['firstTimeDeliveries']} | {p['repeatDeliveries']} | {p['unconfirmedDeliveries']} | {p['faultCount']} |")
    t = report["total"]
    lines += [f"| 合计 | {t['searchedJobs']} | {t['confirmedDeliveries']} | {t['firstTimeDeliveries']} | {t['repeatDeliveries']} | {t['unconfirmedDeliveries']} | {t['faultCount']} |", ""]
    for p in report["platforms"]:
        if p["faults"] or p["dailyLimits"]:
            lines += [f"**{p['label']}故障与上限**", ""]
            for fault in p["faults"]:
                lines.append(f"- {fault['time']}：{fault['reason']}；{fault['retryResult']}。")
            for limit in p["dailyLimits"]:
                lines.append(f"- {limit['time']} 达到网站当日上限：{limit['reason']}")
            lines.append("")
        if p["runningRounds"]:
            lines.append(f"- {p['label']}仍有{p['runningRounds']}轮标记为运行中，数据可能尚未完整。")
    lines += ["统计口径：有效投递总数包含当天首次投递及对历史岗位的再次投递，均须当天实际发送并确认完成；只有网站历史已投状态不计当天成功。首次与再次按本地历史确认记录区分。检索按平台内当天去重，预过滤条目不计，跨平台分别统计。", "故障按失败轮次统计，重试仍失败另计一次，同一轮重复错误日志只计一次；当日上限单独列出。"]
    if report["partial"]:
        lines.append("当前为当天中途预览，非最终日报。")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser()
    root = Path(__file__).resolve().parent.parent
    parser.add_argument("--date", type=date.fromisoformat, default=datetime.now(BEIJING).date())
    parser.add_argument("--database", type=Path, default=root / "get_jobs/data/parallel/workbench.db")
    parser.add_argument("--output", type=Path, default=root / "outputs/日报")
    args = parser.parse_args()
    report = build_report(args.database, args.date)
    args.output.mkdir(parents=True, exist_ok=True)
    for suffix, body in [("json", json.dumps(report, ensure_ascii=False, indent=2)), ("md", markdown(report))]:
        target = args.output / f"实习投递日报-{args.date}.{suffix}"
        temporary = target.with_suffix(target.suffix + ".tmp")
        temporary.write_text(body, encoding="utf-8")
        temporary.replace(target)
    report["reportPath"] = str(args.output / f"实习投递日报-{args.date}.md")
    print(json.dumps(report, ensure_ascii=False))


if __name__ == "__main__":
    main()
