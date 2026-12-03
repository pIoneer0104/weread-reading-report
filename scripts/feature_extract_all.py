import json
import os
import re
import sys
import time

import requests

sys.stdout.reconfigure(encoding="utf-8")

WEREAD_BASE = "https://i.weread.qq.com/api/agent/gateway"
WEREAD_KEY = os.environ.get("WEREAD_API_KEY", "")
DEEPSEEK_BASE = "https://api.deepseek.com"
DEEPSEEK_KEY = os.environ.get("DEEPSEEK_API_KEY", "")
MODEL = "deepseek-chat"

BOOKS_FILE = r"C:\Users\pione\AppData\Local\Temp\all-books.json"
OUT_JSON = r"d:\考研\reading-clock\data\feature-all-v1.json"
OUT_TXT = r"d:\考研\reading-clock\data\feature-all-v1.txt"
OUT_SQL = r"C:\Users\pione\AppData\Local\Temp\feature_all_v1.sql"

MIN_CHAPTER_WORDS = 500
MAX_CHAPTERS = 30
MAX_MARKS = 8

SYSTEM_PROMPT = (
    "你是书籍内容特征抽取器。你只能依据用户提供的材料判断，"
    "不得根据书名联想或外部记忆补充内容。材料不足时降低 confidence，不要编造。"
    "所有输出必须是 JSON。"
)

PROMPT_TEMPLATE = """请根据以下材料，为这本书抽取结构化特征。

【书目】
书名：{title}
作者：{author}
分类：{category}
体量：约 {word_count} 字；全书共 {chapter_count} 章（已过滤封面、版权页等）；平均每章 {avg_words} 字
规则初判：{rule_hint}（这只是按章节数、均章字数、字数方差算出来的，可能是错的，请以材料为准）

【官方简介】
{intro}

【章节标题（仅列出前 {chapter_used} 个，不代表全书章数）】
{chapters}

【读者划线/笔记（{mark_used} 条）】
{marks}

【输出要求】
严格输出一个 JSON 对象，不要 markdown 代码块，不要任何解释文字。字段如下：
{{
  "perspective": "叙述视角，如 第一人称/第三人称限知/全知/群像/多视角，不超过 12 字",
  "themes": ["2-4 个主题标签，名词短语，如 女性处境、城乡迁徙"],
  "tone": "2-4 个词描述情感基调，如 冷峻、克制、荒诞",
  "length_type": "只能是 短章/中篇/长篇/短篇集/合集 之一",
  "motif_tags": ["1-3 个隐性母题，如 自我认同、孤独、逃离"],
  "anthology": true 或 false,
  "anthology_reason": "一句话说明依据，引用章节标题或简介原文",
  "evidence": {{
    "intro": "支持主题判断的简介原句，不超过 30 字，没有则 null",
    "chapter": "支持结构判断的章节证据，不超过 30 字，没有则 null",
    "mark": "支持母题判断的划线原句，不超过 30 字，没有则 null"
  }},
  "confidence": 0.0 到 1.0 之间的小数
}}

判断规则：
1. 短篇集看章节是否各自独立成篇（每章有独立标题、故事人物不同）；章节多不等于短篇集，长篇也可以有几十上百章。
2. 合集指多位作者或多部作品的集合；单一作者的多篇作品算短篇集。
3. 划线是读者自己选的句子，判断母题时优先级高于简介。
4. 简介被截断时不要猜测后半部分。
5. themes 和 motif_tags 用中文，避免空泛词（如 人生、人性）。
6. evidence 只能引用上面给出的章节标题或简介原文，不得自行编造章节序号、总章数或未提供的标题；找不到合适原文就填 null。"""


def weread_call(api_name, **params):
    body = {"api_name": api_name, "skill_version": "1.0.6"}
    body.update(params)
    last_error = None
    for attempt in range(1, 4):
        try:
            resp = requests.post(
                WEREAD_BASE,
                json=body,
                headers={"Authorization": f"Bearer {WEREAD_KEY}"},
                timeout=20,
            )
            if resp.status_code == 499 or resp.status_code >= 500:
                raise RuntimeError(f"HTTP {resp.status_code}")
            data = resp.json()
            errcode = data.get("errcode")
            if errcode == -2014:
                raise RuntimeError("rate limited -2014")
            if errcode not in (None, 0):
                raise RuntimeError(f"errcode={errcode} {data.get('errmsg')}")
            return data
        except Exception as exc:
            last_error = exc
            if attempt < 3:
                time.sleep(1.5 * attempt)
    raise RuntimeError(f"{api_name} 调用失败：{last_error}")


def fetch_chapters(book_id):
    data = weread_call("/book/chapterinfo", bookId=book_id)
    rows = []
    for chapter in data.get("chapters", []):
        words = int(chapter.get("wordCount") or 0)
        if words < MIN_CHAPTER_WORDS:
            continue
        rows.append((chapter.get("title") or "", words))
    return rows[:MAX_CHAPTERS]


def fetch_marks(book_id):
    data = weread_call("/book/bookmarklist", bookId=book_id)
    chapter_titles = {
        c.get("chapterUid"): c.get("title") or ""
        for c in data.get("chapters", [])
    }
    marks = []
    seen = set()
    for item in data.get("updated", []):
        text = (item.get("markText") or "").strip()
        if not text or text in seen:
            continue
        seen.add(text)
        chapter_title = chapter_titles.get(item.get("chapterUid"), "")
        marks.append((chapter_title, text))
        if len(marks) >= MAX_MARKS:
            break
    return marks


def call_deepseek(prompt):
    payload = {
        "model": MODEL,
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": prompt},
        ],
        "temperature": 0.2,
        "max_tokens": 900,
        "response_format": {"type": "json_object"},
    }
    last_error = None
    for attempt in range(1, 4):
        try:
            resp = requests.post(
                f"{DEEPSEEK_BASE}/chat/completions",
                headers={
                    "Authorization": f"Bearer {DEEPSEEK_KEY}",
                    "Content-Type": "application/json",
                },
                json=payload,
                timeout=180,
            )
            if resp.status_code == 429 or resp.status_code >= 500:
                raise RuntimeError(f"HTTP {resp.status_code}")
            resp.raise_for_status()
            return resp.json()
        except Exception as exc:
            last_error = exc
            if attempt < 3:
                time.sleep(2.0 * attempt)
    raise RuntimeError(f"DeepSeek 调用失败：{last_error}")


def parse_json(text):
    cleaned = text.strip()
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```(?:json)?\s*", "", cleaned)
        cleaned = re.sub(r"\s*```$", "", cleaned)
    start = cleaned.find("{")
    end = cleaned.rfind("}")
    if start >= 0 and end > start:
        cleaned = cleaned[start:end + 1]
    return json.loads(cleaned)


def build_prompt(book, chapters, marks):
    chapter_text = "\n".join(
        f"{i}. {title}（{words}）" for i, (title, words) in enumerate(chapters, 1)
    ) or "（无可用章节数据）"
    mark_text = "\n".join(
        f"- [{title}] {text}" if title else f"- {text}" for title, text in marks
    ) or "（这本书没有划线）"
    rule_hint = "疑似短篇集" if book.get("is_anthology") else "疑似长篇"
    intro = book.get("intro") or "（无简介）"
    if not book.get("intro"):
        intro += "　注意：这本书没有简介，请主要依据章节标题判断，confidence 不高于 0.6。"
    return PROMPT_TEMPLATE.format(
        title=book.get("title") or "",
        author=book.get("author") or "",
        category=book.get("category") or "未分类",
        word_count=book.get("word_count") or 0,
        chapter_count=book.get("chapter_count") or 0,
        avg_words=book.get("avg_chapter_words") or 0,
        rule_hint=rule_hint,
        intro=intro,
        chapter_used=len(chapters),
        chapters=chapter_text,
        mark_used=len(marks),
        marks=mark_text,
    )


def _as_list(value):
    if isinstance(value, list):
        return [str(item).strip() for item in value if str(item).strip()]
    if isinstance(value, str) and value.strip():
        return [value.strip()]
    return []


def normalize_feature(feature):
    feature["themes"] = _as_list(feature.get("themes"))
    feature["motif_tags"] = _as_list(feature.get("motif_tags"))
    tone = feature.get("tone")
    if isinstance(tone, list):
        feature["tone"] = "、".join(str(item).strip() for item in tone if str(item).strip())
    if isinstance(feature.get("anthology"), str):
        feature["anthology"] = feature["anthology"].lower() == "true"
    return feature


def load_existing():
    if not os.path.exists(OUT_JSON):
        return {}
    try:
        with open(OUT_JSON, encoding="utf-8") as handle:
            return {r["book_id"]: r for r in json.load(handle)}
    except Exception:
        return {}


def sql_literal(value):
    if value is None:
        return "NULL"
    text = str(value).replace("\\", "\\\\").replace("'", "''")
    return f"'{text}'"


def write_sql(records):
    lines = ["USE reading_clock;", "SET NAMES utf8mb4;", "START TRANSACTION;"]
    written = 0
    for record in records:
        feature = record.get("feature")
        if not feature:
            continue
        evidence = feature.get("evidence") or {}
        lines.append(
            "INSERT INTO book_feature "
            "(book_id, perspective, themes, tone, length_type, motif_tags, evidence, extract_version, extracted_at) VALUES ("
            + ", ".join([
                sql_literal(record["book_id"]),
                sql_literal(feature.get("perspective")),
                sql_literal(json.dumps(feature.get("themes") or [], ensure_ascii=False)),
                sql_literal(feature.get("tone")),
                sql_literal(feature.get("length_type")),
                sql_literal(json.dumps(feature.get("motif_tags") or [], ensure_ascii=False)),
                sql_literal(json.dumps(evidence, ensure_ascii=False)),
                sql_literal("v1"),
                "NOW()",
            ])
            + ") ON DUPLICATE KEY UPDATE "
            "perspective=VALUES(perspective), themes=VALUES(themes), tone=VALUES(tone), "
            "length_type=VALUES(length_type), motif_tags=VALUES(motif_tags), evidence=VALUES(evidence), "
            "extract_version=VALUES(extract_version), extracted_at=NOW();"
        )
        written += 1
    lines.append("COMMIT;")
    with open(OUT_SQL, "w", encoding="utf-8") as handle:
        handle.write("\n".join(lines))
    return written


def render_report(records):
    lines = []
    mismatch_positive = 0
    mismatch_negative = 0
    for record in records:
        feature = record.get("feature") or {}
        if not feature:
            lines.append(f"《{record['title']}》— 失败：{record.get('error')}")
            lines.append("")
            continue
        rule = bool(record.get("rule_is_anthology"))
        model = bool(feature.get("anthology"))
        if rule and not model:
            mismatch_positive += 1
        if not rule and model:
            mismatch_negative += 1
        diff = "一致" if rule == model else "不一致"
        lines.append(f"《{record['title']}》— {record.get('author') or '未知作者'}")
        lines.append(
            f"  规则初判：{'短篇集' if rule else '长篇'}"
            f"　模型判断：{'短篇集' if model else '长篇'}（{diff}）"
        )
        lines.append(f"  长度类型：{feature.get('length_type', '-')}　置信度：{feature.get('confidence', '-')}")
        lines.append(f"  视角：{feature.get('perspective', '-')}")
        lines.append(f"  主题：{'、'.join(feature.get('themes') or [])}")
        lines.append(f"  基调：{feature.get('tone', '-')}")
        lines.append(f"  母题：{'、'.join(feature.get('motif_tags') or [])}")
        lines.append("")
    total = len(records)
    done = sum(1 for r in records if r.get("feature"))
    lines.append(
        f"合计：{total} 本，成功 {done} 本；规则误判短篇集 {mismatch_positive} 本，"
        f"规则漏判短篇集 {mismatch_negative} 本"
    )
    return "\n".join(lines), mismatch_positive, mismatch_negative


def main():
    if not WEREAD_KEY or not DEEPSEEK_KEY:
        print("缺少 WEREAD_API_KEY 或 DEEPSEEK_API_KEY")
        return

    with open(BOOKS_FILE, encoding="utf-8") as handle:
        books = json.load(handle)
    books.sort(
        key=lambda b: (
            int(b.get("ever_finished") or 0),
            int(b.get("read_time_seconds") or 0),
        ),
        reverse=True,
    )

    existing = load_existing()
    records = []
    total = len(books)
    for index, book in enumerate(books, 1):
        book_id = book["book_id"]
        if book_id in existing and existing[book_id].get("feature"):
            records.append(existing[book_id])
            print(f"[{index}/{total}] 跳过（已抽取）《{book['title']}》", flush=True)
            continue

        print(f"[{index}/{total}] 《{book['title']}》", flush=True)
        record = {
            "book_id": book_id,
            "title": book.get("title"),
            "author": book.get("author"),
            "category": book.get("category"),
            "rule_is_anthology": int(book.get("is_anthology") or 0),
            "input": {"intro_chars": len(book.get("intro") or ""), "chapters_used": 0, "marks_used": 0},
            "feature": None,
            "error": None,
            "model_meta": None,
        }
        try:
            chapters = fetch_chapters(book_id)
            time.sleep(1.2)
            marks = fetch_marks(book_id)
            time.sleep(1.2)
            record["input"]["chapters_used"] = len(chapters)
            record["input"]["marks_used"] = len(marks)

            prompt = build_prompt(book, chapters, marks)
            started = time.time()
            response = call_deepseek(prompt)
            elapsed = round(time.time() - started, 2)
            content = response["choices"][0]["message"]["content"]
            record["feature"] = normalize_feature(parse_json(content))
            record["model_meta"] = {
                "model": MODEL,
                "elapsed_s": elapsed,
                "usage": response.get("usage"),
            }
            feature = record["feature"]
            print(
                f"    -> {feature.get('length_type')} / 短篇集={feature.get('anthology')}"
                f" / 置信度={feature.get('confidence')} / {elapsed}s",
                flush=True,
            )
        except Exception as exc:
            record["error"] = str(exc)
            print(f"    !! 失败：{exc}", flush=True)

        records.append(record)
        with open(OUT_JSON, "w", encoding="utf-8") as handle:
            json.dump(records, handle, ensure_ascii=False, indent=2)
        time.sleep(0.5)

    report, mismatch_positive, mismatch_negative = render_report(records)
    with open(OUT_TXT, "w", encoding="utf-8") as handle:
        handle.write(report)

    sql_rows = write_sql(records)
    usage = [r["model_meta"]["usage"] for r in records if r.get("model_meta")]
    prompt_tokens = sum(u.get("prompt_tokens", 0) for u in usage)
    completion_tokens = sum(u.get("completion_tokens", 0) for u in usage)

    print("\n" + report)
    print(
        f"\n完成 {sum(1 for r in records if r.get('feature'))}/{len(records)}；"
        f"规则误判 {mismatch_positive}，规则漏判 {mismatch_negative}；"
        f"token 输入 {prompt_tokens} / 输出 {completion_tokens}"
    )
    print(f"JSON: {OUT_JSON}")
    print(f"报告: {OUT_TXT}")
    print(f"SQL: {OUT_SQL}（{sql_rows} 行）")


if __name__ == "__main__":
    main()
