import json
import os
import sys

import requests

sys.stdout.reconfigure(encoding="utf-8")

BASE = "https://i.weread.qq.com/api/agent/gateway"
KEY = os.environ.get("WEREAD_API_KEY", "")


def call(api_name, **params):
    body = {"api_name": api_name, "skill_version": "1.0.6"}
    body.update(params)
    resp = requests.post(
        BASE,
        json=body,
        headers={"Authorization": f"Bearer {KEY}"},
        timeout=20,
    )
    print(f"{api_name} -> HTTP {resp.status_code}, len={len(resp.text)}")
    return resp.json()


def main():
    if not KEY:
        print("WEREAD_API_KEY 未设置")
        return
    book_id = "33483909"
    chapters = call("/book/chapterinfo", bookId=book_id)
    print(json.dumps(chapters, ensure_ascii=False)[:1200])
    print("----")
    marks = call("/book/bookmarklist", bookId=book_id)
    print(json.dumps(marks, ensure_ascii=False)[:1200])


if __name__ == "__main__":
    main()
