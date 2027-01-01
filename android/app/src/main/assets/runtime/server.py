from __future__ import annotations
import base64, hashlib, json, os, re, shutil, sqlite3, subprocess, tempfile, threading, unicodedata, uuid, zipfile
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from io import BytesIO
from pathlib import Path
from urllib.parse import parse_qs, urlparse
from learning_asset_protocol import learning_root, list_packages, load_manifest, package_path, sha256_file
from offline_audio import OfflineAudioManager
from article_dictionary import ArticleDictionary
from wav_validation import is_valid_wave_file

ROOT=Path(__file__).resolve().parent
CONFIG=json.loads((ROOT/"config.json").read_text(encoding="utf-8"))
DATA=ROOT/"data"; WEB=ROOT/"web"; DATA.mkdir(exist_ok=True)
DB=DATA/"learning.sqlite3"; PORT=int(CONFIG.get("port",8790))
TTS_CACHE=DATA/"tts_cache"; TTS_CACHE_LIMIT=512*1024*1024; TTS_CACHE_LOCK=threading.RLock()
TTS_VOICE_PROFILE="windows-sapi-zira-huihui-v1"
SOURCE=Path(CONFIG.get("word_database","")); MANIFEST=Path(CONFIG.get("fish_manifest",""))
FISH_ROOT=Path(CONFIG.get("fish_source_root",""))
LEARNING_ROOT=learning_root(CONFIG.get("learning_root"))
LOCK=threading.RLock(); MLOCK=threading.Lock(); _manifest=None

def article_dictionary_path():
    configured=str(CONFIG.get("article_dictionary","") or "").strip()
    candidates=[]
    if configured:candidates.append(Path(configured))
    candidates.extend((ROOT/"dictionary"/"offline.db",ROOT.parent/"dictionary"/"offline-v3.db",ROOT/"android"/"app"/"src"/"main"/"assets"/"dictionary"/"offline.db",ROOT.parent/"android"/"app"/"src"/"main"/"assets"/"dictionary"/"offline.db"))
    return next((path for path in candidates if path.is_file()),candidates[0] if candidates else None)

ARTICLE_DICTIONARY=ArticleDictionary(article_dictionary_path())
try: SHANGHAI=ZoneInfo("Asia/Shanghai")
except Exception: SHANGHAI=timezone(timedelta(hours=8))
TOKENS=re.compile(r"[A-Za-z]+(?:['\u2019][A-Za-z]+)*")
MARKER=re.compile(r"^\[\[FTTS:(.*?)\]\]\s*$")

def now():
    return datetime.now(SHANGHAI).replace(microsecond=0).isoformat(timespec="seconds")
def norm(s):
    return unicodedata.normalize("NFKC",str(s or "")).strip().replace("\u2019","'").casefold()
def local():
    c=sqlite3.connect(DB,timeout=30); c.row_factory=sqlite3.Row; c.execute("PRAGMA foreign_keys=ON"); return c
def ro():
    if not SOURCE.is_file(): raise FileNotFoundError(f"词库数据库未找到：{SOURCE}")
    c=sqlite3.connect(SOURCE.resolve().as_uri()+"?mode=ro",uri=True,timeout=30); c.row_factory=sqlite3.Row; return c

def init():
    with LOCK,local() as c:
        c.executescript("""
        CREATE TABLE IF NOT EXISTS app_meta(key TEXT PRIMARY KEY,value TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS word_state(word_key TEXT PRIMARY KEY,l_level INTEGER NOT NULL DEFAULT 0 CHECK(l_level BETWEEN 0 AND 4),s_level INTEGER NOT NULL DEFAULT 0 CHECK(s_level BETWEEN 0 AND 4),l_updated_at TEXT,s_updated_at TEXT,l_due_at TEXT,s_due_at TEXT,global_skip INTEGER NOT NULL DEFAULT 0,global_skip_updated_at TEXT);
        CREATE TABLE IF NOT EXISTS review_events(event_uuid TEXT PRIMARY KEY,word_key TEXT NOT NULL,dimension TEXT NOT NULL,before_level INTEGER,after_level INTEGER,source TEXT NOT NULL,created_at TEXT NOT NULL,note TEXT NOT NULL DEFAULT '');
        CREATE INDEX IF NOT EXISTS review_word_time ON review_events(word_key,created_at);
        CREATE TABLE IF NOT EXISTS study_packs(pack_id TEXT PRIMARY KEY,title TEXT NOT NULL,created_at TEXT NOT NULL,article_count INTEGER NOT NULL,token_occurrences INTEGER NOT NULL,unique_words INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS vocabulary_tasks(task_id TEXT PRIMARY KEY,title TEXT NOT NULL,catalog_key TEXT NOT NULL,source TEXT NOT NULL,catalog_label TEXT NOT NULL,item_count INTEGER NOT NULL,created_at TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS pack_articles(pack_id TEXT NOT NULL REFERENCES study_packs ON DELETE CASCADE,article_id TEXT NOT NULL,title TEXT NOT NULL,category TEXT NOT NULL,source_path TEXT NOT NULL,units_json TEXT NOT NULL,PRIMARY KEY(pack_id,article_id));
        CREATE TABLE IF NOT EXISTS pack_words(pack_id TEXT NOT NULL REFERENCES study_packs ON DELETE CASCADE,word_key TEXT NOT NULL,surface TEXT NOT NULL,meaning TEXT NOT NULL DEFAULT '',ipa TEXT NOT NULL DEFAULT '',example_en TEXT NOT NULL DEFAULT '',example_zh TEXT NOT NULL DEFAULT '',occurrences INTEGER NOT NULL,first_article TEXT NOT NULL,first_en TEXT NOT NULL,first_zh TEXT NOT NULL,PRIMARY KEY(pack_id,word_key));
        CREATE TABLE IF NOT EXISTS word_occurrences(pack_id TEXT NOT NULL REFERENCES study_packs ON DELETE CASCADE,word_key TEXT NOT NULL,article_id TEXT NOT NULL,unit_index INTEGER NOT NULL,ordinal INTEGER NOT NULL,start_utf16 INTEGER NOT NULL,end_utf16 INTEGER NOT NULL,surface TEXT NOT NULL,PRIMARY KEY(pack_id,article_id,unit_index,ordinal));
        CREATE INDEX IF NOT EXISTS occurrence_word ON word_occurrences(pack_id,word_key,article_id,unit_index,ordinal);
        CREATE TABLE IF NOT EXISTS pack_schedule(pack_id TEXT NOT NULL REFERENCES study_packs ON DELETE CASCADE,role TEXT NOT NULL CHECK(role IN ('today','tomorrow')),study_date TEXT NOT NULL,updated_at TEXT NOT NULL,PRIMARY KEY(pack_id,role));
        CREATE TABLE IF NOT EXISTS study_sessions(session_id TEXT PRIMARY KEY,pack_id TEXT NOT NULL REFERENCES study_packs ON DELETE CASCADE,mode TEXT NOT NULL,cursor INTEGER NOT NULL DEFAULT 0,queue_json TEXT NOT NULL,state_json TEXT NOT NULL,status TEXT NOT NULL DEFAULT 'active',updated_at TEXT NOT NULL);
        CREATE INDEX IF NOT EXISTS session_pack_mode ON study_sessions(pack_id,mode,status,updated_at);
        CREATE TABLE IF NOT EXISTS spelling_attempts(attempt_id TEXT PRIMARY KEY,session_id TEXT NOT NULL,word_key TEXT NOT NULL,mode TEXT NOT NULL,typed TEXT NOT NULL,error_count INTEGER NOT NULL,hint_used INTEGER NOT NULL,answer_revealed INTEGER NOT NULL,created_at TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS playback_progress(pack_id TEXT NOT NULL REFERENCES study_packs ON DELETE CASCADE,article_id TEXT NOT NULL,unit_index INTEGER NOT NULL DEFAULT 0,mode TEXT NOT NULL,updated_at TEXT NOT NULL,PRIMARY KEY(pack_id,article_id));
        CREATE TABLE IF NOT EXISTS article_listen_progress(article_id TEXT PRIMARY KEY,unit_index INTEGER NOT NULL DEFAULT 0,mode TEXT NOT NULL DEFAULT 'zh-en',completed INTEGER NOT NULL DEFAULT 0,updated_at TEXT NOT NULL,filter TEXT NOT NULL DEFAULT 'all',include_untested INTEGER NOT NULL DEFAULT 0,pre_read_combos_json TEXT NOT NULL DEFAULT '[]');
        CREATE TABLE IF NOT EXISTS article_reader_progress(article_id TEXT PRIMARY KEY,unit_index INTEGER NOT NULL DEFAULT 0,mode TEXT NOT NULL DEFAULT 'zh-en',updated_at TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS sentence_flags(flag_id TEXT PRIMARY KEY,pack_id TEXT NOT NULL,article_id TEXT NOT NULL,unit_index INTEGER NOT NULL,reason TEXT NOT NULL,created_at TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS legacy_evidence(source TEXT NOT NULL,word_key TEXT NOT NULL,detail_json TEXT NOT NULL,imported_at TEXT NOT NULL,PRIMARY KEY(source,word_key));
        CREATE TABLE IF NOT EXISTS review_due_snapshots(event_uuid TEXT PRIMARY KEY,before_due_at TEXT,after_due_at TEXT);
        CREATE TABLE IF NOT EXISTS rating_requests(request_id TEXT PRIMARY KEY,result_json TEXT NOT NULL,created_at TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS activity_sessions(session_id TEXT PRIMARY KEY,scope_key TEXT NOT NULL,mode TEXT NOT NULL,cursor INTEGER NOT NULL DEFAULT 0,queue_json TEXT NOT NULL,state_json TEXT NOT NULL,status TEXT NOT NULL DEFAULT 'active',updated_at TEXT NOT NULL);
        CREATE INDEX IF NOT EXISTS activity_scope_mode ON activity_sessions(scope_key,mode,status,updated_at);
        """)
        listen_columns={r[1] for r in c.execute("PRAGMA table_info(article_listen_progress)")}
        if "filter" not in listen_columns:c.execute("ALTER TABLE article_listen_progress ADD COLUMN filter TEXT NOT NULL DEFAULT 'all'")
        if "include_untested" not in listen_columns:c.execute("ALTER TABLE article_listen_progress ADD COLUMN include_untested INTEGER NOT NULL DEFAULT 0")
        if "pre_read_combos_json" not in listen_columns:c.execute("ALTER TABLE article_listen_progress ADD COLUMN pre_read_combos_json TEXT NOT NULL DEFAULT '[]'")
    migrate_old_l()
    backfill_occurrences()

def backfill_occurrences():
    with LOCK,local() as c:
        packs=c.execute("SELECT pack_id FROM study_packs WHERE NOT EXISTS(SELECT 1 FROM word_occurrences o WHERE o.pack_id=study_packs.pack_id)").fetchall()
        for p in packs:
            pid=p[0]
            articles=c.execute("SELECT article_id,units_json FROM pack_articles WHERE pack_id=?",(pid,)).fetchall()
            rows=[]
            for a in articles:
                for ui,u in enumerate(json.loads(a["units_json"])):
                    en=str(u.get("en") or "")
                    for ordinal,m in enumerate(TOKENS.finditer(en)):
                        start=len(en[:m.start()].encode("utf-16-le"))//2
                        end=start+len(m.group(0).encode("utf-16-le"))//2
                        rows.append((pid,norm(m.group(0)),a["article_id"],ui,ordinal,start,end,m.group(0)))
            c.executemany("INSERT OR IGNORE INTO word_occurrences VALUES(?,?,?,?,?,?,?,?)",rows)
            if rows:print(f"[索引] 已为任务包 {pid[:8]} 建立 {len(rows)} 个词次语境索引")

def migrate_old_l():
    marker="legacy_listening_v1"
    with LOCK,local() as c:
        if c.execute("SELECT 1 FROM app_meta WHERE key=?",(marker,)).fetchone(): return
    try:
        s=ro()
        try:
            if not s.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='word_progress'").fetchone(): return
            rows=s.execute("SELECT word_key,rating,updated_at FROM word_progress WHERE rating BETWEEN 1 AND 4").fetchall()
        finally:s.close()
    except Exception as e:
        print("[迁移提示] 旧听词记录暂未读取："+str(e)); return
    with LOCK,local() as c:
        for r in rows:
            k=norm(r["word_key"])
            if not k: continue
            stamp=str(r["updated_at"] or now()).replace(" ","T")
            c.execute("INSERT OR IGNORE INTO word_state(word_key) VALUES(?)",(k,))
            state=c.execute("SELECT l_level FROM word_state WHERE word_key=?",(k,)).fetchone()
            if state and state[0]==0:
                c.execute("UPDATE word_state SET l_level=?,l_updated_at=? WHERE word_key=?",(r["rating"],stamp,k))
                eid="legacy-"+hashlib.sha256(k.encode()).hexdigest()[:32]
                c.execute("INSERT OR IGNORE INTO review_events VALUES(?,?,?,?,?,?,?,?)",(eid,k,"L",0,r["rating"],"旧单词学习工具",stamp,"旧记录只读迁入新项目"))
        c.execute("INSERT OR REPLACE INTO app_meta VALUES(?,?)",(marker,now()))
    print(f"[迁移] 已核对旧听词记录 {len(rows)} 条；旧数据库保持只读")

def manifest():
    global _manifest
    if _manifest is not None:return _manifest
    with MLOCK:
        if _manifest is not None:return _manifest
        if not MANIFEST.is_file():_manifest=[];return _manifest
        data=json.loads(MANIFEST.read_text(encoding="utf-8-sig")); out=[]
        for x in data.get("files",[]):
            p=str(x.get("sourcePath") or x.get("archivePath") or "").replace("\\","/")
            if not p:continue
            parts=p.split("/")
            out.append({"id":hashlib.sha256(p.encode("utf-8")).hexdigest()[:24],"path":p,"title":Path(parts[-1]).stem,"category":parts[0] if len(parts)>1 else "未分类","size":int(x.get("size") or 0)})
        _manifest=out
    return _manifest

def article_meta(aid): return next((x for x in manifest() if x["id"]==aid),None)
def parse_text(text):
    units=[]; current=None; lang=None
    for line in text.splitlines():
        m=MARKER.match(line.strip())
        if m:
            tag=m.group(1)
            if tag.startswith("UNIT="):
                if current and (current["en"] or current["zh"]):units.append(current)
                current={"number":tag.partition("=")[2],"en":"","zh":""};lang=None
            elif tag in ("EN","ZH"):
                lang=tag.lower()
                if current is None:current={"number":str(len(units)+1),"en":"","zh":""}
            elif tag=="END_UNIT":
                if current and (current["en"] or current["zh"]):units.append(current)
                current=None;lang=None
            else:lang=None
            continue
        if current is not None and lang in ("en","zh"):
            current[lang]+=("\n" if current[lang] else "")+line
    if current and (current["en"] or current["zh"]):units.append(current)
    return [{"number":u["number"],"en":u["en"].strip(),"zh":u["zh"].strip()} for u in units]
def valid_pre_read_combos(value):
    if isinstance(value,str):
        try:value=json.loads(value)
        except (TypeError,ValueError):value=[]
    if not isinstance(value,list):return []
    return list(dict.fromkeys(str(x) for x in value if re.fullmatch(r"[0-4]:[0-4]",str(x))))

def read_article(aid):
    meta=article_meta(aid)
    if not meta:raise KeyError("找不到这篇文章")
    relative=str(meta["path"] or "").replace("\\","/")
    parts=relative.split("/")
    if not relative or any(part in ("",".","..") for part in parts):raise ValueError("文章路径无效")
    root=FISH_ROOT.resolve()
    p=None
    for candidate in (root/Path(*parts),root/"output"/Path(*parts)):
        resolved=candidate.resolve()
        try:resolved.relative_to(root)
        except ValueError:continue
        if resolved.is_file():p=resolved;break
    if p is None:
        embedded_id="output/"+relative
        digest=hashlib.sha256(embedded_id.encode("utf-8")).hexdigest()
        candidate=(root/".embedded"/digest[:2]/(digest+".txt")).resolve()
        try:candidate.relative_to(root)
        except ValueError:raise ValueError("文章路径超出原书库目录")
        try:stored_id=Path(str(candidate)+".path").read_text(encoding="utf-8").strip()
        except OSError:stored_id=""
        if stored_id==embedded_id and candidate.is_file():p=candidate
    if p is None:raise FileNotFoundError("原书库文章不存在，且 APK 内置文章尚未恢复："+relative)
    if not p.is_file():raise FileNotFoundError("原书库文章不存在："+str(p))
    raw=p.read_bytes()
    try:t=raw.decode("utf-8-sig")
    except UnicodeDecodeError:t=raw.decode("gb18030",errors="replace")
    with LOCK,local() as c: progress=c.execute("SELECT unit_index,mode,completed,updated_at,filter,include_untested,pre_read_combos_json FROM article_listen_progress WHERE article_id=?",(aid,)).fetchone()
    progress_data=dict(progress) if progress else None
    if progress_data:progress_data["pre_read_combos"]=valid_pre_read_combos(progress_data.get("pre_read_combos_json"));progress_data.pop("pre_read_combos_json",None)
    return {**meta,"units":parse_text(t),"progress":progress_data}

def save_article_listen_progress(d):
    aid=str(d.get("article_id") or "").strip(); mode=str(d.get("mode") or "zh-en")
    if not article_meta(aid):raise KeyError("找不到这篇文章")
    if mode not in ("zh-en","en","zh","smart","bilingual","english"):raise ValueError("朗读语言模式不正确")
    level_filter=str(d.get("filter") or "all")
    if level_filter not in ("all","needs") and not re.fullmatch(r"[ls]:[0-4]",level_filter):raise ValueError("熟练度筛选条件不正确")
    include_untested=1 if d.get("include_untested") else 0
    pre_read_combos=valid_pre_read_combos(d.get("pre_read_combos",[]));pre_read_json=json.dumps(pre_read_combos,ensure_ascii=False)
    try:unit=max(0,min(300000,int(d.get("unit_index",0))))
    except (TypeError,ValueError):raise ValueError("文章位置不正确")
    completed=1 if d.get("completed") else 0
    stamp=now()
    with LOCK,local() as c:c.execute("INSERT INTO article_listen_progress(article_id,unit_index,mode,completed,updated_at,filter,include_untested,pre_read_combos_json) VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(article_id) DO UPDATE SET unit_index=excluded.unit_index,mode=excluded.mode,completed=excluded.completed,updated_at=excluded.updated_at,filter=excluded.filter,include_untested=excluded.include_untested,pre_read_combos_json=excluded.pre_read_combos_json",(aid,unit,mode,completed,stamp,level_filter,include_untested,pre_read_json))
    return {"ok":True,"article_id":aid,"unit_index":unit,"mode":mode,"filter":level_filter,"include_untested":bool(include_untested),"pre_read_combos":pre_read_combos,"completed":bool(completed),"updated_at":stamp}

def read_article_reader_progress(aid):
    aid=str(aid or "").strip()
    if not article_meta(aid):raise KeyError("找不到这篇文章")
    with LOCK,local() as c:row=c.execute("SELECT article_id,unit_index,mode,updated_at FROM article_reader_progress WHERE article_id=?",(aid,)).fetchone()
    return {"position":dict(row) if row else None}

def save_article_reader_progress(d):
    aid=str(d.get("article_id") or "").strip()
    if not article_meta(aid):raise KeyError("找不到这篇文章")
    mode=str(d.get("mode") or "zh-en")
    if mode not in ("zh-en","en","zh"):raise ValueError("阅读器配音模式不正确")
    try:unit=max(0,min(300000,int(d.get("unit_index",0))))
    except (TypeError,ValueError):raise ValueError("阅读位置不正确")
    raw_stamp=str(d.get("updated_at") or "")
    try:
        parsed=datetime.fromisoformat(raw_stamp.replace("Z","+00:00"))
        if parsed.tzinfo is None:parsed=parsed.replace(tzinfo=SHANGHAI)
        stamp=parsed.astimezone(SHANGHAI).isoformat(timespec="milliseconds")
    except (TypeError,ValueError):stamp=now()
    with LOCK,local() as c:c.execute("INSERT INTO article_reader_progress(article_id,unit_index,mode,updated_at) VALUES(?,?,?,?) ON CONFLICT(article_id) DO UPDATE SET unit_index=excluded.unit_index,mode=excluded.mode,updated_at=excluded.updated_at",(aid,unit,mode,stamp))
    return {"ok":True,"position":{"article_id":aid,"unit_index":unit,"mode":mode,"updated_at":stamp}}

def states_for(keys):
    keys=list(dict.fromkeys(norm(x) for x in keys if norm(x))); result={}
    with LOCK,local() as c:
        for i in range(0,len(keys),500):
            chunk=keys[i:i+500]; marks=",".join("?" for _ in chunk)
            if chunk:
                for r in c.execute(f"SELECT * FROM word_state WHERE word_key IN ({marks})",chunk):result[r["word_key"]]=dict(r)
    return result
def dictionary(keys):
    out={}; keys=list(dict.fromkeys(norm(x) for x in keys if norm(x)))
    if not SOURCE.is_file():return out
    try:
        s=ro()
        try:
            for i in range(0,len(keys),700):
                chunk=keys[i:i+700]
                if not chunk:continue
                marks=",".join("?" for _ in chunk)
                for r in s.execute(f"SELECT word_key,meaning,ipa,example_en,example_zh FROM lexicon WHERE word_key IN ({marks})",chunk):out[norm(r["word_key"])]=dict(r)
        finally:s.close()
    except Exception as e:print("[词典读取提示]",e)
    return out

def article_dictionary_items(raw_words):
    if not isinstance(raw_words,list):raise ValueError("词形列表格式不正确")
    keys=list(dict.fromkeys(norm(x) for x in raw_words if norm(x)))
    if len(keys)>40000:raise ValueError("单篇文章的不同英文词形超过 4 万")
    glosses=ARTICLE_DICTIONARY.lookup_many(keys);states=states_for(keys);items=[]
    for key in keys:
        state=states.get(key,{})
        items.append({**glosses.get(key,{}),"word_key":key,"word":key,"l_level":int(state.get("l_level",0) or 0),"s_level":int(state.get("s_level",0) or 0),"global_skip":int(state.get("global_skip",0) or 0)})
    return {"items":items}

def catalogs(q=""):
    s=ro()
    try:
        allrows=[dict(r) for r in s.execute("SELECT catalog_key,source,label,relative_path,item_count,display_order FROM catalogs ORDER BY source,display_order,label")]
        q=q.casefold().strip()
        rows=[x for x in allrows if not q or q in str(x["source"]).casefold() or q in str(x["label"]).casefold() or q in str(x["relative_path"] or "").casefold()]
        return {"catalogs":rows,"sources":sorted({x["source"] for x in rows}),"total":len(rows)}
    finally:s.close()

def words(p):
    cat=p.get("catalog","")
    if not cat:return {"items":[],"total_catalog":0,"has_more":False}
    dim="s" if p.get("dim","L").upper()=="S" else "l"; level=p.get("level","all")
    page=max(0,int(p.get("page",0) or 0)); limit=min(100,max(1,int(p.get("limit",40) or 40)))
    query=str(p.get("q","")).strip(); sort=p.get("sort","source")
    where=["e.catalog_key=?"]; args=[cat]
    if query:where.append("(e.word LIKE ? OR e.meaning LIKE ?)");args.extend([f"%{query}%",f"%{query}%"])
    if p.get("pos"):where.append("f.pos=?");args.append(p["pos"])
    if p.get("cefr"):where.append("f.cefr=?");args.append(p["cefr"])
    extra=""
    if level in ("0","1","2","3","4"):extra=f" AND COALESCE(p.{dim}_level,0)=?";args.append(int(level))
    if p.get("hideGraduated")=="1":extra+=" AND COALESCE(p.global_skip,0)=0"
    order={"source":"e.ordinal ASC","alpha":"e.word COLLATE NOCASE ASC,e.ordinal ASC","frequency":"CASE WHEN f.frequency_rank IS NULL THEN 1 ELSE 0 END,f.frequency_rank ASC,e.ordinal ASC","frequency_high":"CASE WHEN f.frequency_value IS NULL THEN 1 ELSE 0 END,f.frequency_value DESC,e.ordinal ASC","pos":"f.pos COLLATE NOCASE ASC,e.ordinal ASC","cefr":"f.cefr COLLATE NOCASE ASC,e.ordinal ASC","random":"random()"}.get(sort,"e.ordinal ASC")
    s=ro()
    try:
        s.execute("CREATE TEMP TABLE progress_overlay(word_key TEXT PRIMARY KEY,l_level INTEGER,s_level INTEGER,global_skip INTEGER)")
        with LOCK,local() as c: ps=[tuple(r) for r in c.execute("SELECT word_key,l_level,s_level,global_skip FROM word_state")]
        s.executemany("INSERT OR REPLACE INTO progress_overlay VALUES(?,?,?,?)",ps)
        r=s.execute("SELECT item_count FROM catalogs WHERE catalog_key=?",(cat,)).fetchone()
        if not r:return {"items":[],"total_catalog":0,"has_more":False}
        sql=f"""SELECT e.entry_key,e.word,e.meaning,e.ipa,e.example_en,e.example_zh,f.pos,f.cefr,f.category,f.frequency_value,f.frequency_rank,f.secondary_rank,
                COALESCE(p.l_level,0) l_level,COALESCE(p.s_level,0) s_level,COALESCE(p.global_skip,0) global_skip
                FROM entries e LEFT JOIN entry_features f ON f.entry_key=e.entry_key AND f.catalog_key=e.catalog_key
                LEFT JOIN progress_overlay p ON p.word_key=lower(replace(e.word,'’',char(39)))
                WHERE {' AND '.join(where)} {extra} ORDER BY {order} LIMIT ? OFFSET ?"""
        args.extend([limit+1,page*limit]); rows=[dict(x) for x in s.execute(sql,args)]
        more=len(rows)>limit
        return {"items":rows[:limit],"total_catalog":int(r[0] or 0),"has_more":more,"page":page}
    finally:s.close()

def create_pack(ids,title):
    ids=list(dict.fromkeys(str(x) for x in ids))
    if not 1<=len(ids)<=3:raise ValueError("请选择1–3篇文章")
    with LOCK,local() as c:
        used={r[0] for r in c.execute("SELECT DISTINCT article_id FROM pack_articles WHERE article_id IN ("+",".join("?" for _ in ids)+")",ids)}
    if used:raise ValueError("所选文章已经加入过学习任务，请从可学习列表选择其他文章")
    arts=[read_article(x) for x in ids]; counts=Counter(); first={}; occurrence_rows=[]
    for a in arts:
        for ui,u in enumerate(a["units"]):
            en=u["en"]
            for ordinal,m in enumerate(TOKENS.finditer(en)):
                surface=m.group(0);k=norm(surface);counts[k]+=1;first.setdefault(k,(surface,a["id"],en,u["zh"]))
                start=len(en[:m.start()].encode("utf-16-le"))//2
                occurrence_rows.append(("",k,a["id"],ui,ordinal,start,start+len(surface.encode("utf-16-le"))//2,surface))
    lex=ARTICLE_DICTIONARY.lookup_many(list(counts)); pid=uuid.uuid4().hex; title=title.strip() or "文章学习包 "+datetime.now().strftime("%Y-%m-%d %H:%M")
    with LOCK,local() as c:
        c.execute("INSERT INTO study_packs VALUES(?,?,?,?,?,?)",(pid,title,now(),len(arts),sum(counts.values()),len(counts)))
        for a in arts:c.execute("INSERT INTO pack_articles VALUES(?,?,?,?,?,?)",(pid,a["id"],a["title"],a["category"],a["path"],json.dumps(a["units"],ensure_ascii=False)))
        c.executemany("INSERT INTO word_occurrences VALUES(?,?,?,?,?,?,?,?)",[(pid,*r[1:]) for r in occurrence_rows])
        batch=[]
        for k,n in counts.items():
            surface,aid,en,zh=first[k]; d=lex.get(k,{})
            batch.append((pid,k,surface,d.get("meaning",""),"","","",n,aid,en,zh))
        c.executemany("INSERT INTO pack_words VALUES(?,?,?,?,?,?,?,?,?,?,?)",batch)
    return get_pack(pid)

def import_learning_asset(content_id):
    package=package_path(LEARNING_ROOT,"ready",str(content_id))
    meta=load_manifest(package,verify_assets=True)
    if meta.get("status")!="ready" or not meta.get("ready_for_reading"):
        raise ValueError("素材包尚未达到可阅读状态")
    unit_asset=next((a for a in meta.get("assets",[]) if a.get("role")=="units"),None)
    if not unit_asset:raise ValueError("ready 素材包缺少 units.jsonl")
    unit_path=package_path(LEARNING_ROOT,"ready",str(content_id),unit_asset.get("relative_path",""))
    units=[]
    for n,line in enumerate(unit_path.read_text(encoding="utf-8-sig").splitlines(),1):
        if not line.strip():continue
        item=json.loads(line)
        en=str(item.get("en") or "").strip();zh=str(item.get("zh") or "").strip()
        if not en or not zh:raise ValueError(f"第 {n} 个学习单元缺少英文或中文")
        units.append({"number":str(n),"unit_id":str(item.get("unit_id") or f"u{n:06d}"),"cue_ids":item.get("cue_ids",[]),"start_ms":item.get("start_ms"),"end_ms":item.get("end_ms"),"en":en,"zh":zh})
    if not units:raise ValueError("素材包没有可学习的句子")
    revision=f"{meta.get('content_revision','1')}.{meta.get('translation_revision',0)}"
    source_path=f"resource://{content_id}/{revision}"
    with LOCK,local() as c:
        existing=c.execute("SELECT pack_id FROM pack_articles WHERE source_path=? ORDER BY rowid LIMIT 1",(source_path,)).fetchone()
    if existing:return {"already_imported":True,"pack":get_pack(existing[0])}
    counts=Counter();first={};occurrence_rows=[]
    article_id="v51-"+str(content_id)
    for ui,u in enumerate(units):
        en=u["en"]
        for ordinal,m in enumerate(TOKENS.finditer(en)):
            surface=m.group(0);key=norm(surface);counts[key]+=1;first.setdefault(key,(surface,article_id,en,u["zh"]))
            start=len(en[:m.start()].encode("utf-16-le"))//2
            occurrence_rows.append((key,article_id,ui,ordinal,start,start+len(surface.encode("utf-16-le"))//2,surface))
    lex=ARTICLE_DICTIONARY.lookup_many(list(counts));pid=uuid.uuid4().hex
    title=str(meta.get("title") or content_id).strip()
    category=str(meta.get("category") or "导入素材")
    with LOCK,local() as c:
        c.execute("INSERT INTO study_packs VALUES(?,?,?,?,?,?)",(pid,title,now(),1,sum(counts.values()),len(counts)))
        c.execute("INSERT INTO pack_articles VALUES(?,?,?,?,?,?)",(pid,article_id,title,category,source_path,json.dumps(units,ensure_ascii=False)))
        c.executemany("INSERT INTO word_occurrences VALUES(?,?,?,?,?,?,?,?)",[(pid,*row) for row in occurrence_rows])
        batch=[]
        for key,count in counts.items():
            surface,aid,en,zh=first[key];entry=lex.get(key,{})
            batch.append((pid,key,surface,entry.get("meaning",""),"","","",count,aid,en,zh))
        c.executemany("INSERT INTO pack_words VALUES(?,?,?,?,?,?,?,?,?,?,?)",batch)
    return {"already_imported":False,"pack":get_pack(pid)}

def create_vocabulary_task(catalog_key,title):
    catalog_key=str(catalog_key or "").strip()
    if not catalog_key:raise ValueError("请选择一个词库分类")
    options=catalogs()
    catalog=next((x for x in options["catalogs"] if x["catalog_key"]==catalog_key),None)
    if not catalog:raise KeyError("找不到所选词库分类")
    task_id=uuid.uuid4().hex
    task_title=str(title or "").strip() or catalog["label"]+" 学习任务"
    with LOCK,local() as c:
        c.execute("INSERT INTO vocabulary_tasks VALUES(?,?,?,?,?,?,?)",(task_id,task_title,catalog_key,catalog["source"],catalog["label"],int(catalog["item_count"] or 0),now()))
    return get_vocabulary_task(task_id)

def get_vocabulary_task(task_id):
    with LOCK,local() as c:
        row=c.execute("SELECT * FROM vocabulary_tasks WHERE task_id=?",(task_id,)).fetchone()
    if not row:raise KeyError("词库学习任务不存在")
    return dict(row)

def list_vocabulary_tasks():
    with LOCK,local() as c:
        return [dict(r) for r in c.execute("SELECT * FROM vocabulary_tasks ORDER BY created_at DESC")]

def vocabulary_task_contexts(task_id,word,page=0,limit=6):
    task=get_vocabulary_task(task_id);key=norm(word);page=max(0,int(page));limit=max(1,min(12,int(limit)));offset=page*limit
    with LOCK,local() as c:
        rows=c.execute("""WITH selected AS (
                SELECT o.pack_id,o.article_id,o.unit_index,MIN(a.title) title FROM word_occurrences o
                JOIN pack_articles a ON a.pack_id=o.pack_id AND a.article_id=o.article_id
                WHERE o.word_key=? GROUP BY o.pack_id,o.article_id,o.unit_index ORDER BY title,o.pack_id,o.article_id,o.unit_index LIMIT ? OFFSET ?
            )
            SELECT o.pack_id,o.article_id,a.title,o.unit_index,o.ordinal,o.start_utf16,o.end_utf16,o.surface,a.units_json
            FROM selected s JOIN word_occurrences o ON o.pack_id=s.pack_id AND o.article_id=s.article_id AND o.unit_index=s.unit_index
            JOIN pack_articles a ON a.article_id=o.article_id AND a.pack_id=o.pack_id
            WHERE o.word_key=? ORDER BY a.title,o.pack_id,o.article_id,o.unit_index,o.ordinal""",(key,limit+1,offset,key)).fetchall()
    out=[];seen_units=set();has_more=False
    for x in rows:
        unit=(x["pack_id"],x["article_id"],x["unit_index"])
        if unit not in seen_units:
            if len(seen_units)>=limit:has_more=True;continue
            seen_units.add(unit)
        u=json.loads(x["units_json"])[x["unit_index"]]
        out.append({"article_id":x["article_id"],"title":x["title"],"unit_index":x["unit_index"],"unit_number":u.get("number",str(x["unit_index"]+1)),"occurrence":x["ordinal"]+1,"start":x["start_utf16"],"end":x["end_utf16"],"surface":x["surface"],"en":u.get("en",""),"zh":u.get("zh","")})
    return {"task_id":task_id,"task_title":task["title"],"word":word,"contexts":out,"page":page,"limit":limit,"total_units":None,"has_more":has_more}

def get_pack(pid):
    with LOCK,local() as c:
        pr=c.execute("SELECT * FROM study_packs WHERE pack_id=?",(pid,)).fetchone()
        if not pr:raise KeyError("学习包不存在")
        pack=dict(pr); arts=[]
        for r in c.execute("SELECT * FROM pack_articles WHERE pack_id=? ORDER BY rowid",(pid,)):
            pos=c.execute("SELECT unit_index,mode,updated_at FROM playback_progress WHERE pack_id=? AND article_id=?",(pid,r["article_id"])).fetchone()
            arts.append({"id":r["article_id"],"title":r["title"],"category":r["category"],"path":r["source_path"],"units":json.loads(r["units_json"]),"playback":dict(pos) if pos else None})
        ws=[dict(r) for r in c.execute("SELECT w.*,COUNT(DISTINCT o.article_id) article_count,COUNT(DISTINCT o.article_id||':'||o.unit_index) unit_count,(SELECT a.rowid*100000000+oo.unit_index*100000+oo.ordinal FROM word_occurrences oo JOIN pack_articles a ON a.pack_id=oo.pack_id AND a.article_id=oo.article_id WHERE oo.pack_id=w.pack_id AND oo.word_key=w.word_key ORDER BY a.rowid,oo.unit_index,oo.ordinal LIMIT 1) first_position FROM pack_words w LEFT JOIN word_occurrences o ON o.pack_id=w.pack_id AND o.word_key=w.word_key WHERE w.pack_id=? GROUP BY w.pack_id,w.word_key ORDER BY w.occurrences DESC,w.word_key",(pid,))]
        schedules=[dict(r) for r in c.execute("SELECT role,study_date,updated_at FROM pack_schedule WHERE pack_id=?",(pid,))]
    article_glosses=ARTICLE_DICTIONARY.lookup_many([x["word_key"] for x in ws])
    for w in ws:
        entry=article_glosses.get(w["word_key"],{})
        w["meaning"]=entry.get("meaning","") if entry.get("found") else ""
        w["pos"]=entry.get("pos","")
        w["translation"]=entry.get("translation","")
        w["definition"]=entry.get("definition","")
        w["learner_definition"]=entry.get("learner_definition","")
        w["form_lemmas"]=entry.get("form_lemmas",[])
        w["dictionary_found"]=bool(entry.get("found"))
    st=states_for([x["word_key"] for x in ws]); buckets={"毕业":0,"听力待练":0,"拼写待练":0,"双项待练":0,"未测":0}
    for w in ws:
        a=st.get(w["word_key"],{}); w["l_level"]=a.get("l_level",0);w["s_level"]=a.get("s_level",0);w["global_skip"]=a.get("global_skip",0)
        l,s=w["l_level"],w["s_level"]
        if w["global_skip"] or (l==1 and s==1):buckets["毕业"]+=1
        elif l==0 and s==0:buckets["未测"]+=1
        elif l!=1 and s!=1:buckets["双项待练"]+=1
        elif l!=1:buckets["听力待练"]+=1
        else:buckets["拼写待练"]+=1
    pack.update({"articles":arts,"words":ws,"buckets":buckets,"schedule":schedules});return pack

def pack_contexts(pid,word,page=0,limit=6):
    k=norm(word);page=max(0,int(page));limit=max(1,min(12,int(limit)));offset=page*limit
    with LOCK,local() as c:
        if not c.execute("SELECT 1 FROM study_packs WHERE pack_id=?",(pid,)).fetchone():raise KeyError("学习包不存在")
        r=c.execute("SELECT surface,meaning FROM pack_words WHERE pack_id=? AND word_key=?",(pid,k)).fetchone()
        if not r:raise KeyError("这个词不在当前学习包")
        rows=c.execute("""WITH selected AS (
                SELECT a.article_id,o.unit_index,a.title,a.rowid article_order FROM word_occurrences o
                JOIN pack_articles a ON a.pack_id=o.pack_id AND a.article_id=o.article_id
                WHERE o.pack_id=? AND o.word_key=? GROUP BY a.article_id,o.unit_index
                ORDER BY article_order,o.unit_index LIMIT ? OFFSET ?
            )
            SELECT o.article_id,a.title,o.unit_index,o.ordinal,o.start_utf16,o.end_utf16,o.surface,a.units_json
            FROM selected s JOIN word_occurrences o ON o.pack_id=? AND o.article_id=s.article_id AND o.unit_index=s.unit_index
            JOIN pack_articles a ON a.pack_id=o.pack_id AND a.article_id=o.article_id
            WHERE o.word_key=? ORDER BY s.article_order,o.unit_index,o.ordinal""",(pid,k,limit+1,offset,pid,k)).fetchall()
    out=[];seen_units=set();has_more=False
    for x in rows:
        unit=(x["article_id"],x["unit_index"])
        if unit not in seen_units:
            if len(seen_units)>=limit:has_more=True;continue
            seen_units.add(unit)
        u=json.loads(x["units_json"])[x["unit_index"]]
        out.append({"article_id":x["article_id"],"title":x["title"],"unit_index":x["unit_index"],"unit_number":u.get("number",str(x["unit_index"]+1)),"occurrence":x["ordinal"]+1,"start":x["start_utf16"],"end":x["end_utf16"],"surface":x["surface"],"en":u.get("en",""),"zh":u.get("zh","")})
    entry=ARTICLE_DICTIONARY.lookup_many([k]).get(k,{})
    return {"word":r["surface"],"meaning":entry.get("meaning","") if entry.get("found") else "","translation":entry.get("translation",""),"definition":entry.get("definition",""),"learner_definition":entry.get("learner_definition",""),"contexts":out,"page":page,"limit":limit,"total_units":None,"has_more":has_more}

def schedule_pack(pid,role):
    if role not in ("today","tomorrow"):raise ValueError("学习日期类型不正确")
    d=datetime.now(SHANGHAI).date()+(timedelta(days=1) if role=="tomorrow" else timedelta())
    with LOCK,local() as c:
        if not c.execute("SELECT 1 FROM study_packs WHERE pack_id=?",(pid,)).fetchone():raise KeyError("学习包不存在")
        c.execute("DELETE FROM pack_schedule WHERE role=?",(role,));c.execute("DELETE FROM pack_schedule WHERE pack_id=?",(pid,));c.execute("INSERT INTO pack_schedule VALUES(?,?,?,?)",(pid,role,d.isoformat(),now()))
    return {"pack_id":pid,"role":role,"study_date":d.isoformat()}

def save_session(d):
    sid=str(d.get("session_id") or "");pid=str(d.get("pack_id") or "");queue=d.get("queue") or []
    if not sid or len(sid)>80 or not pid:raise ValueError("学习进度信息不完整")
    with LOCK,local() as c:
        c.execute("INSERT INTO study_sessions VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(session_id) DO UPDATE SET cursor=excluded.cursor,queue_json=excluded.queue_json,state_json=excluded.state_json,status=excluded.status,updated_at=excluded.updated_at",(sid,pid,str(d.get("mode") or "joint"),max(0,int(d.get("cursor",0))),json.dumps(queue,ensure_ascii=False),json.dumps(d.get("state") or {},ensure_ascii=False),str(d.get("status") or "active"),now()))
    return {"ok":True,"session_id":sid}

def save_activity_session(d):
    sid=str(d.get("session_id") or "");scope=str(d.get("scope_key") or "");mode=str(d.get("mode") or "")
    has_queue="queue" in d;queue=d.get("queue") or [];state=d.get("state") or {};status=str(d.get("status") or "active")
    if not sid or len(sid)>120 or not scope or len(scope)>500 or not mode or len(mode)>300:raise ValueError("学习任务信息不完整")
    if (has_queue and (not isinstance(queue,list) or len(queue)>30000)) or not isinstance(state,dict):raise ValueError("学习任务数据格式不正确")
    if status not in ("active","backlog","completed","replaced","abandoned"):raise ValueError("学习任务状态不正确")
    with LOCK,local() as c:
        c.execute("INSERT INTO activity_sessions VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(session_id) DO UPDATE SET cursor=excluded.cursor,queue_json=CASE WHEN ? THEN excluded.queue_json ELSE activity_sessions.queue_json END,state_json=excluded.state_json,status=excluded.status,updated_at=excluded.updated_at",(sid,scope,mode,max(0,int(d.get("cursor",0))),json.dumps(queue if has_queue else [],ensure_ascii=False),json.dumps(state,ensure_ascii=False),status,now(),int(has_queue)))
    return {"ok":True,"session_id":sid}

def activity_backlog(scope,mode):
    with LOCK,local() as c:
        r=c.execute("SELECT * FROM activity_sessions WHERE scope_key=? AND mode=? AND status IN ('active','backlog') ORDER BY updated_at DESC LIMIT 1",(scope,mode)).fetchone()
    if not r:return {"session":None}
    return {"session":{**dict(r),"queue":json.loads(r["queue_json"]),"state":json.loads(r["state_json"])}}

def latest_activity_sessions():
    with LOCK,local() as c:rows=c.execute("SELECT * FROM activity_sessions WHERE status IN ('active','backlog') ORDER BY updated_at DESC LIMIT 8").fetchall()
    return {"sessions":[{**dict(r),"queue":json.loads(r["queue_json"]),"state":json.loads(r["state_json"])} for r in rows]}

def due_at_level(level,base=None):
    if level in (0,1):return None
    if base:
        try:return (datetime.fromisoformat(base)+timedelta(days=1)).replace(microsecond=0).isoformat(timespec="seconds")
        except Exception:pass
    return (datetime.now(SHANGHAI)+timedelta(days=1)).replace(microsecond=0).isoformat(timespec="seconds")

def infer_previous_due(c,e):
    level=int(e["before_level"] or 0)
    if level in (0,1):return None
    prev=c.execute("SELECT event_uuid,created_at FROM review_events WHERE word_key=? AND dimension=? AND event_uuid<>? AND after_level=? AND created_at<=? ORDER BY created_at DESC LIMIT 1",(e["word_key"],e["dimension"],e["event_uuid"],level,e["created_at"])).fetchone()
    if not prev:return None
    snap=c.execute("SELECT after_due_at FROM review_due_snapshots WHERE event_uuid=?",(prev["event_uuid"],)).fetchone()
    return snap[0] if snap else due_at_level(level,prev["created_at"])

def rate(word,dim,level,source="manual",note="",request_id=""):
    k=norm(word);dim=dim.upper()
    if not k or dim not in ("L","S") or level not in range(1,5):raise ValueError("单词、维度或等级不正确")
    stamp=now();due=due_at_level(level);eid=str(uuid.uuid4());request_id=str(request_id or "")[:180]
    fld="l_level" if dim=="L" else "s_level"; uf=fld.replace("_level","_updated_at");df=fld.replace("_level","_due_at")
    with LOCK,local() as c:
        if request_id:
            old_request=c.execute("SELECT result_json FROM rating_requests WHERE request_id=?",(request_id,)).fetchone()
            if old_request:return json.loads(old_request[0])
        c.execute("INSERT OR IGNORE INTO word_state(word_key) VALUES(?)",(k,));old=c.execute(f"SELECT {fld} FROM word_state WHERE word_key=?",(k,)).fetchone()[0]
        before_due=c.execute(f"SELECT {df} FROM word_state WHERE word_key=?",(k,)).fetchone()[0]
        c.execute(f"UPDATE word_state SET {fld}=?,{uf}=?,{df}=? WHERE word_key=?",(level,stamp,due,k))
        c.execute("INSERT INTO review_events VALUES(?,?,?,?,?,?,?,?)",(eid,k,dim,old,level,source,stamp,note))
        c.execute("INSERT INTO review_due_snapshots VALUES(?,?,?)",(eid,before_due,due))
        result={"event_uuid":eid,"word_key":k,"dimension":dim,"before":old,"level":level,"updated_at":stamp}
        if request_id:c.execute("INSERT INTO rating_requests VALUES(?,?,?)",(request_id,json.dumps(result,ensure_ascii=False),stamp))
    return result

def rate_pair(word,l_level=1,s_level=1,source="manual_joint",request_id=""):
    k=norm(word)
    if not k or l_level not in range(1,5) or s_level not in range(1,5):raise ValueError("单词或等级不正确")
    stamp=now();gid=str(uuid.uuid4());due_l=due_at_level(l_level);due_s=due_at_level(s_level);request_id=str(request_id or "")[:180]
    with LOCK,local() as c:
        if request_id:
            old_request=c.execute("SELECT result_json FROM rating_requests WHERE request_id=?",(request_id,)).fetchone()
            if old_request:return json.loads(old_request[0])
        c.execute("INSERT OR IGNORE INTO word_state(word_key) VALUES(?)",(k,))
        out=[]
        for dim,level,due in (("L",l_level,due_l),("S",s_level,due_s)):
            fld="l_level" if dim=="L" else "s_level";uf=fld.replace("_level","_updated_at");df=fld.replace("_level","_due_at");old=c.execute(f"SELECT {fld} FROM word_state WHERE word_key=?",(k,)).fetchone()[0];before_due=c.execute(f"SELECT {df} FROM word_state WHERE word_key=?",(k,)).fetchone()[0];eid=str(uuid.uuid4())
            c.execute(f"UPDATE word_state SET {fld}=?,{uf}=?,{df}=? WHERE word_key=?",(level,stamp,due,k))
            c.execute("INSERT INTO review_events VALUES(?,?,?,?,?,?,?,?)",(eid,k,dim,old,level,source,stamp,"joint_group:"+gid));out.append({"event_uuid":eid,"dimension":dim,"before":old,"level":level})
            c.execute("INSERT INTO review_due_snapshots VALUES(?,?,?)",(eid,before_due,due))
        result={"group_id":gid,"word_key":k,"events":out,"updated_at":stamp}
        if request_id:c.execute("INSERT INTO rating_requests VALUES(?,?,?)",(request_id,json.dumps(result,ensure_ascii=False),stamp))
    return result

def undo_group(gid):
    stamp=now()
    with LOCK,local() as c:
        ev=c.execute("SELECT * FROM review_events WHERE source='manual_joint' AND note=? ORDER BY dimension",("joint_group:"+str(gid),)).fetchall()
        if len(ev)!=2 or {e["dimension"] for e in ev}!={"L","S"}:raise KeyError("找不到完整的联合评级记录")
        for e in ev:
            fld="l_level" if e["dimension"]=="L" else "s_level";tf=fld.replace("_level","_updated_at")
            r=c.execute(f"SELECT {tf} FROM word_state WHERE word_key=?",(e["word_key"],)).fetchone()
            if not r or r[0]!=e["created_at"]:raise ValueError("这两项记录之后又更新过，不能整体撤销")
        for e in ev:
            fld="l_level" if e["dimension"]=="L" else "s_level";tf=fld.replace("_level","_updated_at");df=fld.replace("_level","_due_at");v=int(e["before_level"] or 0);uid=str(uuid.uuid4());snap=c.execute("SELECT before_due_at FROM review_due_snapshots WHERE event_uuid=?",(e["event_uuid"],)).fetchone();due=snap[0] if snap else infer_previous_due(c,e)
            c.execute(f"UPDATE word_state SET {fld}=?,{tf}=?,{df}=? WHERE word_key=?",(v,stamp,due,e["word_key"]))
            c.execute("INSERT INTO review_events VALUES(?,?,?,?,?,?,?,?)",(uid,e["word_key"],e["dimension"],e["after_level"],v,"undo",stamp,"撤销联合评级 "+str(gid)))
    return {"ok":True,"word_key":ev[0]["word_key"]}

def skip_word(word,enabled):
    k=norm(word)
    if not k:raise ValueError("单词不能为空")
    stamp=now();eid=str(uuid.uuid4());v=int(bool(enabled))
    with LOCK,local() as c:
        c.execute("INSERT OR IGNORE INTO word_state(word_key) VALUES(?)",(k,));old=c.execute("SELECT global_skip FROM word_state WHERE word_key=?",(k,)).fetchone()[0]
        c.execute("UPDATE word_state SET global_skip=?,global_skip_updated_at=? WHERE word_key=?",(v,stamp,k))
        c.execute("INSERT INTO review_events VALUES(?,?,?,?,?,?,?,?)",(eid,k,"GLOBAL",old,v,"manual",stamp,"全局免练设置"))
    return {"event_uuid":eid,"word_key":k,"global_skip":v}

def undo(eid):
    stamp=now()
    with LOCK,local() as c:
        e=c.execute("SELECT * FROM review_events WHERE event_uuid=?",(eid,)).fetchone()
        if not e:raise KeyError("找不到这条记录")
        dim=e["dimension"];fld={"L":"l_level","S":"s_level","GLOBAL":"global_skip"}.get(dim)
        tf={"L":"l_updated_at","S":"s_updated_at","GLOBAL":"global_skip_updated_at"}.get(dim)
        row=c.execute(f"SELECT {fld} value,{tf} changed FROM word_state WHERE word_key=?",(e["word_key"],)).fetchone()
        if not row or row["changed"]!=e["created_at"]:raise ValueError("这项记录之后又更新过，请手动改等级")
        v=int(e["before_level"] or 0);uid=str(uuid.uuid4())
        if dim=="GLOBAL":c.execute(f"UPDATE word_state SET {fld}=?,{tf}=? WHERE word_key=?",(v,stamp,e["word_key"]))
        else:
            df="l_due_at" if dim=="L" else "s_due_at";snap=c.execute("SELECT before_due_at FROM review_due_snapshots WHERE event_uuid=?",(e["event_uuid"],)).fetchone();due=snap[0] if snap else infer_previous_due(c,e)
            c.execute(f"UPDATE word_state SET {fld}=?,{tf}=?,{df}=? WHERE word_key=?",(v,stamp,due,e["word_key"]))
        c.execute("INSERT INTO review_events VALUES(?,?,?,?,?,?,?,?)",(uid,e["word_key"],dim,e["after_level"],v,"undo",stamp,"撤销 "+eid))
    return {"word_key":e["word_key"],"dimension":dim,"level":v}

def stats():
    with LOCK,local() as c:
        r=c.execute("SELECT COUNT(*) n,SUM(l_level=1) l1,SUM(s_level=1) s1,SUM(global_skip=1) skip FROM word_state").fetchone()
        today=datetime.now(SHANGHAI).date().isoformat();ev=c.execute("SELECT COUNT(*) FROM review_events WHERE substr(created_at,1,10)=?",(today,)).fetchone()[0]
        packs=c.execute("SELECT COUNT(*) FROM study_packs").fetchone()[0]
    return {"tracked_words":r["n"] or 0,"l1":r["l1"] or 0,"s1":r["s1"] or 0,"global_skip":r["skip"] or 0,"events_today":ev,"packs":packs}

def _valid_cached_tts(path):
    return is_valid_wave_file(path)

def _prune_tts_cache():
    try:
        files=[path for path in TTS_CACHE.glob("[0-9a-f]"*64+".wav") if path.is_file()]
        total=sum(path.stat().st_size for path in files)
        if total<=TTS_CACHE_LIMIT:return
        for path in sorted(files,key=lambda item:item.stat().st_mtime):
            try: size=path.stat().st_size;path.unlink();total-=size
            except OSError: pass
            if total<=TTS_CACHE_LIMIT*3//4:break
    except OSError:
        pass

def _run_windows_speech(text,lang,rate,exe,script):
    with tempfile.NamedTemporaryFile(prefix="tri_tts_",suffix=".wav",delete=False) as f:output=Path(f.name)
    try:output.unlink()
    except OSError:pass
    try:
        payload=base64.b64encode(json.dumps({"text":text},ensure_ascii=False).encode("utf-8")).decode("ascii")
        proc=subprocess.run([exe,"-NoProfile","-NonInteractive","-ExecutionPolicy","Bypass","-File",str(script),lang,str(rate),str(output)],input=payload,text=True,encoding="utf-8",errors="replace",capture_output=True,timeout=35,cwd=str(ROOT))
        if proc.returncode:raise RuntimeError((proc.stderr or proc.stdout or "Windows 系统语音生成失败").strip()[-1200:])
        audio=output.read_bytes()
        if len(audio)<44 or not audio.startswith(b"RIFF") or audio[8:12]!=b"WAVE":raise RuntimeError("Windows 系统语音没有生成有效音频")
        return audio
    except subprocess.TimeoutExpired as e:raise RuntimeError("Windows 系统语音生成超时，请重试") from e
    finally:
        try:output.unlink(missing_ok=True)
        except OSError:pass

def synthesize_windows_speech(text,lang,rate,use_cache=True):
    exe=shutil.which("powershell.exe") or shutil.which("powershell")
    script=ROOT/"windows_tts.ps1"
    if not exe or not script.is_file():raise RuntimeError("本机 Windows 语音备用服务不可用")
    text=str(text or "").strip();lang=str(lang or "en").lower()
    if lang not in ("en","zh") or not text or len(text)>1200:raise ValueError("语音内容或语言参数不正确")
    try:rate=max(.55,min(1.35,float(rate)))
    except Exception:rate=1.0
    if not use_cache:return _run_windows_speech(text,lang,rate,exe,script)
    normalized_text=" ".join(unicodedata.normalize("NFKC",text).split())
    cache_key=hashlib.sha256(json.dumps({"text":normalized_text,"lang":lang,"rate":round(rate,3),"voice_profile":TTS_VOICE_PROFILE,"voice_script_sha256":hashlib.sha256(script.read_bytes()).hexdigest()},ensure_ascii=False,sort_keys=True,separators=(",",":")).encode("utf-8")).hexdigest()
    TTS_CACHE.mkdir(parents=True,exist_ok=True)
    cached=TTS_CACHE/f"{cache_key}.wav"
    with TTS_CACHE_LOCK:
        if _valid_cached_tts(cached):
            try:os.utime(cached,None)
            except OSError:pass
            return cached.read_bytes()
        if cached.exists():
            try:cached.unlink()
            except OSError:pass
    audio=_run_windows_speech(text,lang,rate,exe,script)
    with TTS_CACHE_LOCK:
        # Write through a sibling temporary file so readers never see partial WAV data.
        with tempfile.NamedTemporaryFile(prefix=f"tri_tts_{cache_key[:12]}_",suffix=".wav",dir=TTS_CACHE,delete=False) as f:
            cache_temp=Path(f.name)
            f.write(audio)
        try:
            os.replace(cache_temp,cached)
            _prune_tts_cache()
        finally:
            try:cache_temp.unlink(missing_ok=True)
            except OSError:pass
    return audio

AUDIO_MANAGER=OfflineAudioManager(DATA/"offline_audio",lambda text,lang,rate:synthesize_windows_speech(text,lang,rate,use_cache=False))

def build_offline_audio_items(payload):
    if not isinstance(payload,dict):raise ValueError("离线音频请求格式不正确")
    task_kind=str(payload.get("task_kind") or "")
    task_id=str(payload.get("task_id") or "").strip()
    if not task_id:raise ValueError("请先选择一个文章或词库任务")
    items=[]
    if task_kind=="article":
        pack=get_pack(task_id); selected=str(payload.get("article_id") or "")
        articles=[a for a in pack["articles"] if not selected or a["id"]==selected]
        if selected and not articles:raise KeyError("所选文章不属于这个任务")
        for article in articles:
            for index,unit in enumerate(article["units"]):
                unit_id=str(unit.get("unit_id") or f"u{index+1:06d}")
                for language,text,kind in (("zh",unit.get("zh"),"sentence_zh"),("en",unit.get("en"),"sentence_en")):
                    value=str(text or "").strip()
                    if value:items.append({"item_id":f"{article['id']}:{unit_id}:{language}","unit_id":unit_id,"article_id":article["id"],"type":kind,"language":language,"text":value,"rate":payload.get("zh_rate" if language=="zh" else "en_rate",1.0)})
    elif task_kind=="vocabulary":
        task=get_vocabulary_task(task_id); limit=max(1,min(5000,int(payload.get("limit",100))))
        dimension="S" if str(payload.get("dimension") or "L").upper()=="S" else "L"
        level=str(payload.get("level") or "all")
        if level not in {"all","0","1","2","3","4"}:raise ValueError("词库等级筛选不正确")
        page=0; selected_words=[]
        while len(selected_words)<limit:
            result=words({"catalog":task["catalog_key"],"dim":dimension,"level":"all","sort":"source","page":page,"limit":100})
            batch=result["items"]
            if not batch:break
            for entry in batch:
                current=int(entry.get(dimension.lower()+"_level",0) or 0)
                if level=="all" and current==1:continue
                if level!="all" and current!=int(level):continue
                selected_words.append(entry)
                if len(selected_words)>=limit:break
            page+=1
            if not result.get("has_more"):break
        for index,entry in enumerate(selected_words):
            word=str(entry.get("word") or "").strip(); meaning=str(entry.get("meaning") or "").strip()
            key=str(entry.get("entry_key") or word)
            if word:items.append({"item_id":f"{key}:word","word_key":norm(word),"type":"word_en","language":"en","text":word,"rate":payload.get("en_rate",1.0)})
            if meaning:items.append({"item_id":f"{key}:meaning","word_key":norm(word),"type":"word_zh","language":"zh","text":meaning,"rate":payload.get("zh_rate",1.0)})
    else:raise ValueError("task_kind 只能是 article 或 vocabulary")
    if not items:raise ValueError("当前筛选没有可以预生成的语音")
    if len(items)>20_000:raise ValueError("本次生成项目超过 20,000 条；请分文章或缩小词库数量")
    return items

def export_data():
    with LOCK,local() as c:
        packs=[dict(r) for r in c.execute("SELECT * FROM study_packs ORDER BY created_at,pack_id")]
        vocabulary_tasks=[dict(r) for r in c.execute("SELECT * FROM vocabulary_tasks ORDER BY created_at,task_id")]
        articles=[dict(r) for r in c.execute("SELECT * FROM pack_articles ORDER BY pack_id,rowid")]
        pack_words=[dict(r) for r in c.execute("SELECT * FROM pack_words ORDER BY pack_id,word_key")]
        occurrences=[dict(r) for r in c.execute("SELECT * FROM word_occurrences ORDER BY pack_id,article_id,unit_index,ordinal")]
        states=[dict(r) for r in c.execute("SELECT * FROM word_state ORDER BY word_key")]
        events=[dict(r) for r in c.execute("SELECT * FROM review_events ORDER BY created_at,event_uuid")]
        due=[dict(r) for r in c.execute("SELECT * FROM review_due_snapshots")]
        requests=[dict(r) for r in c.execute("SELECT * FROM rating_requests")]
        sessions=[dict(r) for r in c.execute("SELECT * FROM activity_sessions")]
        study=[dict(r) for r in c.execute("SELECT * FROM study_sessions")]
        attempts=[dict(r) for r in c.execute("SELECT * FROM spelling_attempts")]
        playback=[dict(r) for r in c.execute("SELECT * FROM playback_progress")]
        listen_progress=[dict(r) for r in c.execute("SELECT * FROM article_listen_progress")]
        reader_progress=[dict(r) for r in c.execute("SELECT * FROM article_reader_progress")]
        flags=[dict(r) for r in c.execute("SELECT * FROM sentence_flags")]
        schedules=[dict(r) for r in c.execute("SELECT * FROM pack_schedule")]
        evidence=[dict(r) for r in c.execute("SELECT * FROM legacy_evidence")]
    return {"format":"english-three-in-one-progress","schema_version":4,"exported_at":now(),"study_packs":packs,"vocabulary_tasks":vocabulary_tasks,"pack_articles":articles,"pack_words":pack_words,"word_occurrences":occurrences,"states":states,"events":events,"due_snapshots":due,"rating_requests":requests,"activity_sessions":sessions,"study_sessions":study,"spelling_attempts":attempts,"playback_progress":playback,"article_listen_progress":listen_progress,"article_reader_progress":reader_progress,"sentence_flags":flags,"pack_schedule":schedules,"legacy_evidence":evidence}

def import_data(data):
    if not isinstance(data,dict) or data.get("format")!="english-three-in-one-progress" or int(data.get("schema_version",0)) not in (1,2,3,4):raise ValueError("备份格式或版本不兼容")
    added=changed=0
    imported={"study_packs":0,"vocabulary_tasks":0,"pack_articles":0,"pack_words":0,"word_occurrences":0}
    with LOCK,local() as c:
        # Restore task definitions and their embedded article/word content first,
        # so all task-linked sessions and progress rows below have their parents.
        for x in data.get("study_packs",[]):
            pid=str(x.get("pack_id") or "")
            if not pid:continue
            cur=c.execute("INSERT OR IGNORE INTO study_packs VALUES(?,?,?,?,?,?)",(pid,str(x.get("title") or "导入的文章任务"),str(x.get("created_at") or now()),max(0,int(x.get("article_count",0) or 0)),max(0,int(x.get("token_occurrences",0) or 0)),max(0,int(x.get("unique_words",0) or 0))))
            imported["study_packs"]+=cur.rowcount
        for x in data.get("vocabulary_tasks",[]):
            tid=str(x.get("task_id") or "");catalog=str(x.get("catalog_key") or "")
            if not tid or not catalog:continue
            cur=c.execute("INSERT OR IGNORE INTO vocabulary_tasks VALUES(?,?,?,?,?,?,?)",(tid,str(x.get("title") or "导入的词库任务"),catalog,str(x.get("source") or ""),str(x.get("catalog_label") or catalog),max(0,int(x.get("item_count",0) or 0)),str(x.get("created_at") or now())))
            imported["vocabulary_tasks"]+=cur.rowcount
        for x in data.get("pack_articles",[]):
            pid=str(x.get("pack_id") or "");aid=str(x.get("article_id") or "");units=x.get("units_json")
            if not pid or not aid or not c.execute("SELECT 1 FROM study_packs WHERE pack_id=?",(pid,)).fetchone():continue
            try:
                parsed=json.loads(units) if isinstance(units,str) else units
                if not isinstance(parsed,list):continue
                units_json=json.dumps(parsed,ensure_ascii=False)
            except (TypeError,ValueError):continue
            cur=c.execute("INSERT OR IGNORE INTO pack_articles VALUES(?,?,?,?,?,?)",(pid,aid,str(x.get("title") or aid),str(x.get("category") or ""),str(x.get("source_path") or ""),units_json))
            imported["pack_articles"]+=cur.rowcount
        for x in data.get("pack_words",[]):
            pid=str(x.get("pack_id") or "");word=norm(x.get("word_key") or "")
            if not pid or not word or not c.execute("SELECT 1 FROM study_packs WHERE pack_id=?",(pid,)).fetchone():continue
            cur=c.execute("INSERT OR IGNORE INTO pack_words VALUES(?,?,?,?,?,?,?,?,?,?,?)",(pid,word,str(x.get("surface") or word),str(x.get("meaning") or ""),str(x.get("ipa") or ""),str(x.get("example_en") or ""),str(x.get("example_zh") or ""),max(0,int(x.get("occurrences",0) or 0)),str(x.get("first_article") or ""),str(x.get("first_en") or ""),str(x.get("first_zh") or "")))
            imported["pack_words"]+=cur.rowcount
        for x in data.get("word_occurrences",[]):
            pid=str(x.get("pack_id") or "");word=norm(x.get("word_key") or "");aid=str(x.get("article_id") or "")
            if not pid or not word or not aid or not c.execute("SELECT 1 FROM pack_articles WHERE pack_id=? AND article_id=?",(pid,aid)).fetchone():continue
            cur=c.execute("INSERT OR IGNORE INTO word_occurrences VALUES(?,?,?,?,?,?,?,?)",(pid,word,aid,max(0,int(x.get("unit_index",0) or 0)),max(0,int(x.get("ordinal",0) or 0)),max(0,int(x.get("start_utf16",0) or 0)),max(0,int(x.get("end_utf16",0) or 0)),str(x.get("surface") or word)))
            imported["word_occurrences"]+=cur.rowcount
        for e in data.get("events",[]):
            eid=str(e.get("event_uuid") or "");k=norm(e.get("word_key",""));d=e.get("dimension")
            if not eid or not k or d not in ("L","S","GLOBAL"):continue
            cur=c.execute("INSERT OR IGNORE INTO review_events VALUES(?,?,?,?,?,?,?,?)",(eid,k,d,e.get("before_level"),e.get("after_level"),"同步导入",e.get("created_at") or now(),e.get("note","")));added+=cur.rowcount
        for x in data.get("due_snapshots",[]):
            if x.get("event_uuid"):c.execute("INSERT OR REPLACE INTO review_due_snapshots VALUES(?,?,?)",(str(x["event_uuid"]),x.get("before_due_at"),x.get("after_due_at")))
        for x in data.get("rating_requests",[]):
            if x.get("request_id") and x.get("result_json"):c.execute("INSERT OR IGNORE INTO rating_requests VALUES(?,?,?)",(str(x["request_id"]),str(x["result_json"]),x.get("created_at") or now()))
        for x in data.get("states",[]):
            k=norm(x.get("word_key",""))
            if not k:continue
            c.execute("INSERT OR IGNORE INTO word_state(word_key) VALUES(?)",(k,))
            r=c.execute("SELECT * FROM word_state WHERE word_key=?",(k,)).fetchone()
            for d in ("l","s"):
                v=int(x.get(d+"_level",0) or 0);t=x.get(d+"_updated_at")
                if v not in range(5) or not t:continue
                if not r[d+"_updated_at"] or str(t)>str(r[d+"_updated_at"]):
                    c.execute(f"UPDATE word_state SET {d}_level=?,{d}_updated_at=?,{d}_due_at=? WHERE word_key=?",(v,t,x.get(d+"_due_at"),k));changed+=1
            if x.get("global_skip_updated_at") and (not r["global_skip_updated_at"] or str(x["global_skip_updated_at"])>str(r["global_skip_updated_at"])):
                c.execute("UPDATE word_state SET global_skip=?,global_skip_updated_at=? WHERE word_key=?",(int(x.get("global_skip",0)),x["global_skip_updated_at"],k));changed+=1
        for x in data.get("activity_sessions",[]):
            if x.get("session_id") and x.get("scope_key") and x.get("mode"):
                c.execute("INSERT OR IGNORE INTO activity_sessions VALUES(?,?,?,?,?,?,?,?)",(str(x["session_id"]),str(x["scope_key"]),str(x["mode"]),max(0,int(x.get("cursor",0))),str(x.get("queue_json") or "[]"),str(x.get("state_json") or "{}"),str(x.get("status") or "backlog"),str(x.get("updated_at") or now())))
        for x in data.get("study_sessions",[]):
            if x.get("session_id") and c.execute("SELECT 1 FROM study_packs WHERE pack_id=?",(x.get("pack_id"),)).fetchone():
                c.execute("INSERT OR IGNORE INTO study_sessions VALUES(?,?,?,?,?,?,?,?)",(str(x["session_id"]),str(x["pack_id"]),str(x.get("mode") or "joint"),max(0,int(x.get("cursor",0))),str(x.get("queue_json") or "[]"),str(x.get("state_json") or "{}"),str(x.get("status") or "backlog"),str(x.get("updated_at") or now())))
        for x in data.get("spelling_attempts",[]):
            if x.get("attempt_id"):c.execute("INSERT OR IGNORE INTO spelling_attempts VALUES(?,?,?,?,?,?,?,?,?)",(str(x["attempt_id"]),str(x.get("session_id") or ""),norm(x.get("word_key") or ""),str(x.get("mode") or "A"),str(x.get("typed") or "")[:160],max(0,int(x.get("error_count",0))),int(bool(x.get("hint_used"))),int(bool(x.get("answer_revealed"))),str(x.get("created_at") or now())))
        for x in data.get("playback_progress",[]):
            if c.execute("SELECT 1 FROM pack_articles WHERE pack_id=? AND article_id=?",(x.get("pack_id"),x.get("article_id"))).fetchone():c.execute("INSERT OR REPLACE INTO playback_progress VALUES(?,?,?,?,?)",(x["pack_id"],x["article_id"],max(0,int(x.get("unit_index",0))),str(x.get("mode") or "reader"),str(x.get("updated_at") or now())))
        article_ids={x["id"] for x in manifest()}
        for x in data.get("article_listen_progress",[]):
            aid=str(x.get("article_id") or "");mode=str(x.get("mode") or "zh-en");stamp=str(x.get("updated_at") or now());level_filter=str(x.get("filter") or "all");pre_read_json=json.dumps(valid_pre_read_combos(x.get("pre_read_combos_json",x.get("pre_read_combos",[]))),ensure_ascii=False)
            if aid not in article_ids or mode not in ("zh-en","en","zh","smart","bilingual","english") or (level_filter not in ("all","needs") and not re.fullmatch(r"[ls]:[0-4]",level_filter)):continue
            current=c.execute("SELECT updated_at FROM article_listen_progress WHERE article_id=?",(aid,)).fetchone()
            if not current or stamp>str(current[0]):c.execute("INSERT OR REPLACE INTO article_listen_progress(article_id,unit_index,mode,completed,updated_at,filter,include_untested,pre_read_combos_json) VALUES(?,?,?,?,?,?,?,?)",(aid,max(0,int(x.get("unit_index",0))),mode,int(bool(x.get("completed"))),stamp,level_filter,int(bool(x.get("include_untested"))),pre_read_json))
        for x in data.get("article_reader_progress",[]):
            aid=str(x.get("article_id") or "");mode=str(x.get("mode") or "zh-en");stamp=str(x.get("updated_at") or now())
            if aid not in article_ids or mode not in ("zh-en","en","zh"):continue
            current=c.execute("SELECT updated_at FROM article_reader_progress WHERE article_id=?",(aid,)).fetchone()
            if not current or stamp>str(current[0]):c.execute("INSERT OR REPLACE INTO article_reader_progress VALUES(?,?,?,?)",(aid,max(0,min(300000,int(x.get("unit_index",0)))),mode,stamp))
        for x in data.get("sentence_flags",[]):
            if x.get("flag_id") and c.execute("SELECT 1 FROM pack_articles WHERE pack_id=? AND article_id=?",(x.get("pack_id"),x.get("article_id"))).fetchone():c.execute("INSERT OR IGNORE INTO sentence_flags VALUES(?,?,?,?,?,?)",(x["flag_id"],x["pack_id"],x["article_id"],max(0,int(x.get("unit_index",0))),str(x.get("reason") or "难句"),str(x.get("created_at") or now())))
        for x in data.get("pack_schedule",[]):
            if x.get("role") in ("today","tomorrow") and c.execute("SELECT 1 FROM study_packs WHERE pack_id=?",(x.get("pack_id"),)).fetchone():c.execute("INSERT OR REPLACE INTO pack_schedule VALUES(?,?,?,?)",(x["pack_id"],x["role"],str(x.get("study_date") or ""),str(x.get("updated_at") or now())))
        for x in data.get("legacy_evidence",[]):
            if x.get("source") and norm(x.get("word_key")):c.execute("INSERT OR REPLACE INTO legacy_evidence VALUES(?,?,?,?)",(str(x["source"]),norm(x["word_key"]),str(x.get("detail_json") or "{}"),str(x.get("imported_at") or now())))
    return {"events_added":added,"state_fields_updated":changed,**{k+"_added":v for k,v in imported.items()}}

def import_typewords(blob):
    if len(blob)>50*1024*1024:raise ValueError("TypeWords备份超过50MB")
    with zipfile.ZipFile(BytesIO(blob)) as z:
        names=[n for n in z.namelist() if n.replace("\\","/").endswith("data.json")]
        if not names:raise ValueError("ZIP内没有data.json")
        d=json.loads(z.read(names[0]).decode("utf-8-sig"))
    saved=d.get("val",{}).get("PracticeSaveWord",{}).get("val",{})
    if not isinstance(saved,dict):raise ValueError("没有找到 PracticeSaveWord 数据")
    ev=defaultdict(set)
    for x in (saved.get("taskWordsStr") or {}).values():
        for w in x or []:
            if isinstance(w,str):ev[norm(w)].add("当前任务")
    pr=saved.get("practiceData") or {}
    for key in ("wordsStr","wrongWordsStr","excludeWords","allWrongWords"):
        for w in pr.get(key,[]) or []:
            if isinstance(w,str):ev[norm(w)].add(key)
    for key in ("wrongTimesMap","ratingMap"):
        if isinstance(pr.get(key),dict):
            for w in pr[key]:ev[norm(w)].add(key)
    ev={k:v for k,v in ev.items() if k}
    with LOCK,local() as c:
        for k,tags in ev.items():c.execute("INSERT OR REPLACE INTO legacy_evidence VALUES(?,?,?,?)",("TypeWords",k,json.dumps({"evidence":sorted(tags),"note":"只保留旧练习证据，未换算为S等级"},ensure_ascii=False),now()))
    return {"evidence_words":len(ev),"mapped_to_spelling_level":0}

class Handler(BaseHTTPRequestHandler):
    server_version="EnglishThreeInOne/0.1"
    def log_message(self,fmt,*args):print(self.log_date_time_string(),fmt%args)
    def body(self):
        n=int(self.headers.get("Content-Length","0"))
        if n>512*1024*1024:raise ValueError("备份文件超过 512 MB，请先检查是否误选了其他文件")
        return self.rfile.read(n)
    def jbody(self):return json.loads(self.body().decode("utf-8"))
    def sendj(self,d,status=200):
        b=json.dumps(d,ensure_ascii=False).encode("utf-8");self.send_response(status);self.send_header("Content-Type","application/json; charset=utf-8");self.send_header("Content-Length",str(len(b)));self.send_header("Cache-Control","no-store");self.end_headers();self.wfile.write(b)
    def do_GET(self):
        u=urlparse(self.path);p=u.path;q=parse_qs(u.query)
        try:
            if p=="/api/health":
                try:
                    s=ro()
                    try: nc=s.execute("SELECT COUNT(*) FROM catalogs").fetchone()[0];ne=s.execute("SELECT COUNT(*) FROM entries").fetchone()[0]
                    finally:s.close()
                    ok=True;err=""
                except Exception as e:nc=ne=0;ok=False;err=str(e)
                self.sendj({"ok":True,"app":"英语三合一学习系统","port":PORT,"word_source_ready":ok,"catalogs":nc,"entries":ne,"word_source_error":err,"fish_manifest_ready":bool(manifest()),"fish_articles":len(manifest()),"fish_source_ready":FISH_ROOT.is_dir(),"stats":stats()});return
            if p=="/api/catalogs":self.sendj(catalogs(q.get("q",[""])[0]));return
            if p=="/api/dictionary/status":self.sendj(ARTICLE_DICTIONARY.status());return
            if p=="/api/dictionary/lookup":
                word=q.get("word",q.get("q",[""]))[0];context=q.get("context",[""])[0]
                self.sendj(ARTICLE_DICTIONARY.lookup(word,context));return
            if p=="/api/words":self.sendj(words({k:v[0] for k,v in q.items()}));return
            if p=="/api/word":
                k=norm(q.get("q",[""])[0]);self.sendj({"word_key":k,**dictionary([k]).get(k,{}),**states_for([k]).get(k,{})});return
            if p=="/api/learning-assets":
                items=list_packages(LEARNING_ROOT,"ready",ready_only=True)
                self.sendj({"root":str(LEARNING_ROOT),"items":items});return
            if p=="/api/articles":
                status=q.get("status",["unassigned"])[0]
                if status not in ("all","completed","incomplete","unassigned"):raise ValueError("文章任务筛选条件不正确")
                query=q.get("q",[""])[0].casefold().strip();cat=q.get("category",[""])[0]
                tasks={}
                with LOCK,local() as c:
                    rows=c.execute("""SELECT pa.article_id,sp.pack_id,sp.title,
                        CASE WHEN COALESCE((SELECT status FROM (
                            SELECT ss.status,ss.updated_at FROM study_sessions ss WHERE ss.pack_id=sp.pack_id
                            UNION ALL SELECT av.status,av.updated_at FROM activity_sessions av WHERE av.scope_key='pack:'||sp.pack_id
                          ) ORDER BY updated_at DESC LIMIT 1),'')='completed'
                        THEN 'completed' ELSE 'incomplete' END AS task_status
                        FROM pack_articles pa JOIN study_packs sp ON sp.pack_id=pa.pack_id
                        ORDER BY sp.created_at DESC,pa.rowid""").fetchall()
                for row in rows:tasks.setdefault(row["article_id"],dict(row))
                allx=[]
                for source in manifest():
                    x=dict(source);parts=[part for part in str(x.get("path") or "").split("/") if part]
                    x["directories"]=parts[:-1] or ["未分类"]
                    task=tasks.get(x["id"])
                    x["task_status"]=task["task_status"] if task else "unassigned"
                    x["task_id"]=task["pack_id"] if task else ""
                    x["task_title"]=task["title"] if task else ""
                    allx.append(x)
                if status!="all":allx=[x for x in allx if x["task_status"]==status]
                if cat:allx=[x for x in allx if x["category"]==cat]
                if query:allx=[x for x in allx if query in x["title"].casefold() or query in x["path"].casefold()]
                page=max(0,int(q.get("page",["0"])[0]));lim=min(500,max(1,int(q.get("limit",["40"])[0])))
                self.sendj({"items":allx[page*lim:(page+1)*lim],"total":len(allx),"page":page,"has_more":(page+1)*lim<len(allx),"categories":sorted({x["category"] for x in manifest()})});return
            if p.startswith("/api/listen-article/"):
                aid=p.split("/",3)[3]
                self.sendj(read_article(aid));return
            if p=="/api/reader-progress":
                self.sendj(read_article_reader_progress(q.get("article_id",[""])[0]));return
            if p=="/api/packs":
                with LOCK,local() as c:
                    allp=[dict(x) for x in c.execute("SELECT * FROM study_packs ORDER BY created_at DESC")]
                    for x in allp:x["schedule"]=[dict(y) for y in c.execute("SELECT role,study_date FROM pack_schedule WHERE pack_id=?",(x["pack_id"],))]
                self.sendj({"packs":allp,"vocabulary_tasks":list_vocabulary_tasks()});return
            if p=="/api/vocab-tasks":self.sendj({"tasks":list_vocabulary_tasks()});return
            if p.startswith("/api/vocab-task/") and p.endswith("/contexts"):
                z=p.strip("/").split("/")
                if len(z)!=4:raise ValueError("词库语境请求格式错误")
                self.sendj(vocabulary_task_contexts(z[2],q.get("word",[""])[0],q.get("page",["0"])[0],q.get("limit",["6"])[0]));return
            if p.startswith("/api/vocab-task/"):
                self.sendj(get_vocabulary_task(p.split("/",3)[3]));return
            if p=="/api/pack-contexts":
                self.sendj(pack_contexts(q.get("pack_id",[""])[0],q.get("word",[""])[0],q.get("page",["0"])[0],q.get("limit",["6"])[0]));return
            if p=="/api/session":
                pid=q.get("pack_id",[""])[0];mode=q.get("mode",["joint"])[0]
                with LOCK,local() as c:r=c.execute("SELECT * FROM study_sessions WHERE pack_id=? AND mode=? AND status IN ('backlog','active') ORDER BY updated_at DESC LIMIT 1",(pid,mode)).fetchone()
                self.sendj({"session":({**dict(r),"queue":json.loads(r["queue_json"]),"state":json.loads(r["state_json"])} if r else None)});return
            if p=="/api/activity-session":self.sendj(activity_backlog(q.get("scope_key",[""])[0],q.get("mode",[""])[0]));return
            if p=="/api/activity-sessions":self.sendj(latest_activity_sessions());return
            if p.startswith("/api/pack/") and p.endswith("/contexts"):
                z=p.strip("/").split("/")
                if len(z)!=4:raise ValueError("语境请求格式错误")
                self.sendj(pack_contexts(z[2],q.get("word",[""])[0],q.get("page",["0"])[0],q.get("limit",["6"])[0]));return
            if p.startswith("/api/pack/"):self.sendj(get_pack(p.split("/",3)[3]));return
            if p=="/api/stats":self.sendj(stats());return
            if p=="/api/export":self.sendj(export_data());return
            if p=="/api/tts/status":self.sendj({"windows_fallback":bool(shutil.which("powershell.exe") and (ROOT/"windows_tts.ps1").is_file())});return
            if p=="/api/offline-audio/queues":self.sendj({"queues":AUDIO_MANAGER.list_queues(q.get("task_id",[""])[0])});return
            if p=="/api/offline-audio/jobs":self.sendj({"jobs":AUDIO_MANAGER.list_jobs(q.get("task_id",[""])[0])});return
            if p.startswith("/api/offline-audio/jobs/"):
                self.sendj(AUDIO_MANAGER.get_job(p.rsplit("/",1)[-1]));return
            if p.startswith("/api/offline-audio/queue/"):
                self.sendj(AUDIO_MANAGER.load_queue(p.rsplit("/",1)[-1]));return
            if p.startswith("/api/offline-audio/object/"):
                sha=p.rsplit("/",1)[-1];path=AUDIO_MANAGER._object_path(sha)
                if not AUDIO_MANAGER._valid_object(sha):raise KeyError("离线音频文件不存在或校验失败")
                size=path.stat().st_size;self.send_response(200);self.send_header("Content-Type","audio/wav");self.send_header("Content-Length",str(size));self.send_header("Cache-Control","no-store");self.end_headers()
                with path.open("rb") as stream:shutil.copyfileobj(stream,self.wfile,1024*1024)
                return
            if p=="/api/history":
                k=norm(q.get("word",[""])[0])
                with LOCK,local() as c: ev=[dict(x) for x in c.execute("SELECT * FROM review_events WHERE word_key=? ORDER BY created_at DESC LIMIT 20",(k,))]
                self.sendj({"events":ev});return
            if p=="/":
                b=(WEB/"index.html").read_bytes();ct="text/html; charset=utf-8"
            elif p in ("/app.js","/styles.css"):
                f=WEB/p[1:]
                if not f.is_file():self.send_error(404);return
                b=f.read_bytes();ct="text/javascript; charset=utf-8" if p.endswith(".js") else "text/css; charset=utf-8"
            else:self.send_error(404);return
            self.send_response(200);self.send_header("Content-Type",ct);self.send_header("Content-Length",str(len(b)));self.end_headers();self.wfile.write(b)
        except KeyError as e:self.sendj({"error":str(e)},404)
        except Exception as e:self.sendj({"error":str(e)},500)
    def do_POST(self):
        p=urlparse(self.path).path
        try:
            if p=="/api/tts":
                d=self.jbody();audio=synthesize_windows_speech(d.get("text",""),d.get("lang","en"),d.get("rate",1))
                self.send_response(200);self.send_header("Content-Type","audio/wav");self.send_header("Content-Length",str(len(audio)));self.send_header("Cache-Control","no-store");self.end_headers();self.wfile.write(audio);return
            if p=="/api/offline-audio/prepare":
                d=self.jbody();items=build_offline_audio_items(d)
                result=AUDIO_MANAGER.prepare({"task_kind":d.get("task_kind"),"task_id":d.get("task_id"),"article_id":d.get("article_id",""),"revision":d.get("revision","1"),"title":d.get("title","")},items)
                self.sendj(result,202);return
            if p.startswith("/api/offline-audio/job/") and p.endswith("/cancel"):
                self.sendj(AUDIO_MANAGER.cancel(p.strip("/").split("/")[-2]));return
            if p.startswith("/api/offline-audio/job/") and p.endswith("/retry"):
                self.sendj(AUDIO_MANAGER.retry(p.strip("/").split("/")[-2]));return
            if p=="/api/word-lookup":
                self.sendj(article_dictionary_items(self.jbody().get("words",[])));return
            if p=="/api/dictionary/batch":
                self.sendj(article_dictionary_items(self.jbody().get("words",[])));return
            if p=="/api/rate":
                d=self.jbody();self.sendj(rate(d.get("word",""),d.get("dimension","L"),int(d.get("level",0)),d.get("source","manual"),d.get("note",""),d.get("request_id","")));return
            if p=="/api/rate-pair":
                d=self.jbody();self.sendj(rate_pair(d.get("word",""),int(d.get("l_level",1)),int(d.get("s_level",1)),d.get("source","manual_joint"),d.get("request_id","")));return
            if p=="/api/undo-group":
                d=self.jbody();self.sendj(undo_group(d.get("group_id","")));return
            if p=="/api/session":
                self.sendj(save_session(self.jbody()));return
            if p=="/api/activity-session":
                self.sendj(save_activity_session(self.jbody()));return
            if p=="/api/listen-article-progress":
                self.sendj(save_article_listen_progress(self.jbody()));return
            if p=="/api/reader-progress":
                self.sendj(save_article_reader_progress(self.jbody()));return
            if p=="/api/spelling-attempt":
                d=self.jbody();aid=str(d.get("attempt_id") or uuid.uuid4())[:180]
                with LOCK,local() as c:c.execute("INSERT OR IGNORE INTO spelling_attempts VALUES(?,?,?,?,?,?,?,?,?)",(aid,str(d.get("session_id") or ""),norm(d.get("word") or ""),str(d.get("mode") or "A"),str(d.get("typed") or "")[:160],max(0,int(d.get("error_count",0))),int(bool(d.get("hint_used"))),int(bool(d.get("answer_revealed"))),now()))
                self.sendj({"ok":True,"attempt_id":aid});return
            if p=="/api/global-skip":
                d=self.jbody();self.sendj(skip_word(d.get("word",""),d.get("enabled",False)));return
            if p=="/api/undo":
                d=self.jbody();self.sendj(undo(d.get("event_uuid","")));return
            if p=="/api/packs":
                d=self.jbody();self.sendj(create_pack(d.get("article_ids",[]),d.get("title","")),201);return
            if p=="/api/vocab-tasks":
                d=self.jbody();self.sendj(create_vocabulary_task(d.get("catalog_key",""),d.get("title","")),201);return
            if p.startswith("/api/pack/") and p.endswith("/position"):
                z=p.strip("/").split("/")
                if len(z)!=4:raise ValueError("播放位置格式错误")
                d=self.jbody()
                with LOCK,local() as c:
                    row=c.execute("SELECT units_json FROM pack_articles WHERE pack_id=? AND article_id=?",(z[2],d.get("article_id",""))).fetchone()
                    if not row:raise KeyError("这篇文章不属于当前学习包")
                    index=int(d.get("unit_index",0));total=len(json.loads(row[0]))
                    if index<0 or index>=max(1,total):raise ValueError("语段位置超出文章范围")
                    c.execute("INSERT OR REPLACE INTO playback_progress VALUES(?,?,?,?,?)",(z[2],d.get("article_id",""),index,d.get("mode","reader"),now()))
                self.sendj({"ok":True});return
            if p.startswith("/api/pack/") and p.endswith("/schedule"):
                z=p.strip("/").split("/")
                if len(z)!=4:raise ValueError("学习日期格式错误")
                d=self.jbody();self.sendj(schedule_pack(z[2],d.get("role","")));return
            if p=="/api/flags":
                d=self.jbody();fid=str(uuid.uuid4())
                with LOCK,local() as c:c.execute("INSERT INTO sentence_flags VALUES(?,?,?,?,?,?)",(fid,d.get("pack_id",""),d.get("article_id",""),int(d.get("unit_index",0)),d.get("reason","难句"),now()))
                self.sendj({"ok":True,"flag_id":fid});return
            if p=="/api/import":self.sendj(import_data(self.jbody()));return
            if p=="/api/import-learning-asset":
                d=self.jbody();self.sendj(import_learning_asset(str(d.get("content_id") or "")));return
            if p=="/api/import/typewords":self.sendj(import_typewords(self.body()));return
            self.send_error(404)
        except KeyError as e:self.sendj({"error":str(e)},404)
        except (ValueError,json.JSONDecodeError) as e:self.sendj({"error":str(e)},400)
        except Exception as e:self.sendj({"error":str(e)},500)

_ANDROID_SERVER = None
_ANDROID_SERVER_THREAD = None
_ANDROID_SERVER_START_LOCK = threading.Lock()

def start_background_checked():
    """Start the embedded Android HTTP service without blocking Chaquopy."""
    global _ANDROID_SERVER, _ANDROID_SERVER_THREAD
    with _ANDROID_SERVER_START_LOCK:
        if _ANDROID_SERVER_THREAD is not None and _ANDROID_SERVER_THREAD.is_alive():
            return ""
        try:
            init()
            AUDIO_MANAGER.recover()
            server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
            server.daemon_threads = True
            thread = threading.Thread(target=server.serve_forever, name="english-learning-http", daemon=True)
            _ANDROID_SERVER = server
            _ANDROID_SERVER_THREAD = thread
            thread.start()
            return ""
        except Exception as error:
            _ANDROID_SERVER = None
            _ANDROID_SERVER_THREAD = None
            return f"{type(error).__name__}: {error}"

def main():
    init();AUDIO_MANAGER.recover();srv=ThreadingHTTPServer(("127.0.0.1",PORT),Handler)
    print(f"英语三合一学习系统已启动：http://127.0.0.1:{PORT}")
    print("仅监听本机；按 Ctrl+C 停止。")
    try:srv.serve_forever()
    except KeyboardInterrupt:print("\n系统已停止。")
    finally:srv.server_close()
if __name__=="__main__":main()
