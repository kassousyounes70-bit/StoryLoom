#!/usr/bin/env python3
"""
StoryLoom Desktop (Windows) — Multi-Style Offline Animation Studio
Supports:
  1) أسلوب عرائس الكراكوز المورّق (karagoz-paper-puppets v2.0)
  2) Storybook Pencil (storybook-pencil v1.0)
"""
import json
import os
import subprocess
import sys
import threading
import time
import tkinter as tk
from tkinter import filedialog, messagebox, scrolledtext, ttk

if getattr(sys, "frozen", False):
    APP_DIR = os.path.dirname(os.path.abspath(sys.executable))
    RES_DIR = getattr(sys, "_MEIPASS", APP_DIR)
else:
    APP_DIR = os.path.dirname(os.path.abspath(__file__))
    RES_DIR = APP_DIR

if RES_DIR not in sys.path:
    sys.path.insert(0, RES_DIR)
if APP_DIR not in sys.path:
    sys.path.insert(0, APP_DIR)

# Static top-level imports so PyInstaller auto-bundles both engines!
from karagoz_engine_v2 import find_ffmpeg, render_v2  # noqa: E402
from storybook_pencil_engine import render_storybook_pencil  # noqa: E402
import audio_mixer  # noqa: E402
import text_shaper  # noqa: E402
import rig_engine  # noqa: E402
import plugin_loader  # noqa: E402
import catalog_client  # noqa: E402
import webbrowser

# StoryLoom Theme
BG = "#110D1E"
CARD = "#1D152E"
CARD_HOVER = "#261C3B"
GOLD = "#EECE78"
CYAN = "#76E0F0"
CREAM = "#F6EDDA"
MUTED = "#B3A9C4"
OK_GREEN = "#8BE28B"
ERR_RED = "#FF7B7B"
INPUT_BG = "#141024"

STYLES = [
    {
        "id": "karagoz-paper-puppets",
        "name": "أسلوب عرائس الكراكوز المورّق",
        "version": "2.0.0",
        "accent": GOLD,
        "badge": "Collage & Puppets",
        "desc": "دمى ورقية مفصلية بأسلوب الكولاج مع دبابيس نحاسية، خلفيات متحركة، مركبات وعناصر، ومؤثرات جوية داخل ملف story_v2.json واحد.",
        "example": "the_last_night_v2.json",
        "renderer": render_v2,
    },
    {
        "id": "storybook-pencil",
        "name": "Storybook Pencil",
        "version": "1.0.0",
        "accent": CYAN,
        "badge": "Pencil & Watercolour",
        "desc": "رسم يدوي بقلم الرصاص مع مسحات ألوان مائية شفافة، ورق دافئ محبّب، تظليل مائل، واهتزاز خطوط حيّ (Line Boil) داخل نفس ملف story_v2.json.",
        "example": "cottage_lantern_v2.json",
        "renderer": render_storybook_pencil,
    },
]

def _refresh_plugin_styles():
    base_ids = {"karagoz-paper-puppets", "storybook-pencil"}
    STYLES[:] = [s for s in STYLES if s.get("id") in base_ids]
    for p in plugin_loader.discover_plugins(os.path.join(APP_DIR, "styles"), skip_ids=base_ids):
        STYLES.append(p)

_refresh_plugin_styles()



def read_resource(rel_path):
    for base in (APP_DIR, RES_DIR):
        full = os.path.join(base, rel_path)
        if os.path.exists(full):
            with open(full, "r", encoding="utf-8") as f:
                return f.read()
    return ""


def build_full_skill_prompt(style):
    sid = style["id"]
    skill = read_resource(os.path.join("styles", sid, "SKILL.md")).strip()
    schema = read_resource(os.path.join("styles", sid, "references", "story_schema_v2.md")).strip()
    example = read_resource(os.path.join("styles", sid, "examples", style["example"])).strip()
    parts = []
    if skill:
        parts.append(skill)
    if schema:
        parts.append("---\n" + schema)
    if example:
        parts.append("---\nمثال مرجعي لملف story_v2.json:\n```json\n" + example + "\n```")
    return "\n\n".join(parts)


class StoryLoomDesktopApp:
    def __init__(self, root):
        self.root = root
        self.root.title("StoryLoom Desktop — استوديو الأساليب")
        self.root.geometry("940x760")
        self.root.minsize(780, 640)
        self.root.configure(bg=BG)

        self.out_dir = os.path.join(APP_DIR, "output")
        os.makedirs(self.out_dir, exist_ok=True)
        self.audio_dir = os.path.join(APP_DIR, "audio")
        os.makedirs(self.audio_dir, exist_ok=True)
        self.last_video = None
        self.rendering = False
        self.current_style = None

        self.quality_var = tk.StringVar(value="auto")
        self.music_var = tk.BooleanVar(value=True)
        self.auto_open_var = tk.BooleanVar(value=True)
        self.status_var = tk.StringVar(value="جاهز")
        self.online_catalog = None
        self.update_info = None
        self.catalog_status = "جارٍ التحقق من التحديثات..."
        self.styles_dir = os.path.join(APP_DIR, "styles")
        os.makedirs(self.styles_dir, exist_ok=True)

        self._configure_ttk()
        self.container = tk.Frame(self.root, bg=BG)
        self.container.pack(fill="both", expand=True)
        self.show_gallery()
        self._fetch_catalog_async()

    def _configure_ttk(self):
        style = ttk.Style()
        try:
            style.theme_use("clam")
        except Exception:
            pass
        style.configure(
            "Gold.Horizontal.TProgressbar",
            troughcolor=CARD,
            background=GOLD,
            bordercolor=CARD,
            lightcolor=GOLD,
            darkcolor=GOLD,
            thickness=14,
        )

    def _clear_container(self):
        for w in self.container.winfo_children():
            w.destroy()

    def _ffmpeg_status(self):
        try:
            find_ffmpeg()
            return ("FFmpeg: جاهز", OK_GREEN)
        except Exception:
            return ("FFmpeg: غير موجود (ضعه بجانب البرنامج)", ERR_RED)

    # ---------------- GALLERY SCREEN ----------------
    def show_gallery(self):
        self.current_style = None
        self._clear_container()

        hdr = tk.Frame(self.container, bg=BG, padx=26, pady=20)
        hdr.pack(fill="x")
        ff_txt, ff_col = self._ffmpeg_status()
        tk.Label(hdr, text=ff_txt, bg=BG, fg=ff_col, font=("Segoe UI", 9, "bold")).pack(side="left")

        right = tk.Frame(hdr, bg=BG)
        right.pack(side="right")
        tk.Label(right, text="StoryLoom", bg=BG, fg=GOLD, font=("Segoe UI", 26, "bold")).pack(anchor="e")
        tk.Label(right, text="اختر أسلوب التحريك للبدء (يعمل بدون إنترنت)", bg=BG, fg=MUTED, font=("Segoe UI", 11)).pack(anchor="e")

        body = tk.Frame(self.container, bg=BG, padx=26, pady=10)
        body.pack(fill="both", expand=True)

        for st in STYLES:
            accent = st["accent"]
            card = tk.Frame(body, bg=CARD, padx=22, pady=18, highlightbackground=accent, highlightthickness=1)
            card.pack(fill="x", pady=10)

            top = tk.Frame(card, bg=CARD)
            top.pack(fill="x")
            tk.Label(top, text=f"{st['badge']}  ·  v{st['version']}", bg="#291E40", fg=accent, font=("Segoe UI", 9, "bold"), padx=10, pady=3).pack(side="left")
            tk.Label(top, text=st["name"], bg=CARD, fg=accent, font=("Segoe UI", 17, "bold")).pack(side="right")

            tk.Label(
                card,
                text=st["desc"],
                bg=CARD,
                fg=CREAM,
                font=("Segoe UI", 10),
                wraplength=780,
                justify="right",
                anchor="e",
            ).pack(fill="x", pady=(10, 12))

            btn = tk.Button(
                card,
                text="فتح هذا الأسلوب",
                command=lambda s=st: self.show_studio(s),
                bg=accent,
                fg=BG,
                activebackground=CREAM,
                font=("Segoe UI", 10, "bold"),
                relief="flat",
                padx=20,
                pady=7,
                cursor="hand2",
            )
            btn_row = tk.Frame(card, bg=CARD)
            btn_row.pack(fill="x")
            btn.pack_forget()
            tk.Button(btn_row, text="فتح هذا الأسلوب", command=lambda s=st: self.show_studio(s), bg=accent, fg=BG, activebackground=CREAM, font=("Segoe UI", 10, "bold"), relief="flat", padx=20, pady=7, cursor="hand2").pack(side="right")
            remote_styles = (self.online_catalog or {}).get("styles") or []
            rem = next((r for r in remote_styles if r.get("id") == st["id"]), None)
            if rem:
                inst_v = catalog_client.get_installed_version(self.styles_dir, st["id"], st["version"])
                if catalog_client.is_newer_version(rem.get("version"), inst_v):
                    tk.Button(btn_row, text=f"تحديث الأسلوب (v{rem.get('version')})", command=lambda r=rem: self._download_style(r), bg=CARD, fg=GOLD, font=("Segoe UI", 9, "bold"), relief="solid", bd=1, padx=12, pady=5, cursor="hand2").pack(side="left", padx=(0, 8))
                if rem.get("preview_url"):
                    tk.Button(btn_row, text="معاينة", command=lambda u=rem["preview_url"]: webbrowser.open(u), bg=CARD, fg=CYAN, font=("Segoe UI", 9), relief="solid", bd=1, padx=12, pady=5, cursor="hand2").pack(side="left")

        # Optional update banner from Vercel catalog
        if self.update_info:
            ub = tk.Frame(body, bg="#2C213D", padx=16, pady=10, highlightbackground=GOLD, highlightthickness=1)
            ub.pack(fill="x", pady=(0, 8), before=body.winfo_children()[0] if body.winfo_children() else None)
            tk.Label(ub, text=f"يتوفر إصدار جديد من البرنامج: v{self.update_info.get('latest')}", bg="#2C213D", fg=GOLD, font=("Segoe UI", 10, "bold")).pack(side="right")
            u_url = self.update_info.get("url", "")
            if u_url:
                tk.Button(ub, text="فتح صفحة التحديث", command=lambda u=u_url: webbrowser.open(u), bg=GOLD, fg=BG, font=("Segoe UI", 9, "bold"), relief="flat", padx=10, pady=3, cursor="hand2").pack(side="left")

        footer = tk.Frame(self.container, bg=BG, padx=26, pady=14)
        footer.pack(fill="x", side="bottom")
        tk.Label(
            footer,
            text=f"{self.catalog_status}  —  كل أسلوب مستقل بمخططه ومهارته.",
            bg=BG,
            fg=MUTED,
            font=("Segoe UI", 9),
        ).pack(anchor="e")

    # ---------------- STUDIO SCREEN ----------------
    def show_studio(self, style):
        self.current_style = style
        self.status_var.set("جاهز — ألصق ملف story_v2.json أو حمّل المثال المرجعي.")
        accent = style["accent"]
        self._clear_container()

        # Header
        hdr = tk.Frame(self.container, bg=BG, padx=20, pady=12)
        hdr.pack(fill="x")
        tk.Button(
            hdr,
            text="← العودة إلى الأساليب",
            command=self.show_gallery,
            bg=CARD,
            fg=CYAN,
            font=("Segoe UI", 9, "bold"),
            relief="solid",
            bd=1,
            padx=12,
            pady=4,
            cursor="hand2",
        ).pack(side="left")

        right_hdr = tk.Frame(hdr, bg=BG)
        right_hdr.pack(side="right")
        tk.Label(right_hdr, text=style["name"], bg=BG, fg=accent, font=("Segoe UI", 18, "bold")).pack(anchor="e")
        tk.Label(right_hdr, text=f"v{style['version']} — {style['badge']}", bg=BG, fg=MUTED, font=("Segoe UI", 9)).pack(anchor="e")

        # Card 1: Skill Export
        c1 = tk.Frame(self.container, bg=CARD, padx=16, pady=10, highlightbackground=CYAN, highlightthickness=1)
        c1.pack(fill="x", padx=20, pady=(0, 8))
        tk.Label(c1, text="1) أرسل مهارة هذا الأسلوب لنموذج الذكاء الاصطناعي ليولّد story_v2.json", bg=CARD, fg=accent, font=("Segoe UI", 10, "bold"), anchor="e").pack(fill="x")
        b1 = tk.Frame(c1, bg=CARD)
        b1.pack(fill="x", pady=(6, 0))
        tk.Button(b1, text="نسخ المهارة الكاملة", command=self.copy_skill, bg=accent, fg=BG, font=("Segoe UI", 10, "bold"), relief="flat", padx=16, pady=5, cursor="hand2").pack(side="right", padx=(8, 0))
        tk.Button(b1, text="حفظ المهارة كملف .md", command=self.save_skill_file, bg=CARD, fg=CYAN, font=("Segoe UI", 10), relief="solid", bd=1, padx=14, pady=4, cursor="hand2").pack(side="right")

        # Card 2: JSON Editor
        c2 = tk.Frame(self.container, bg=CARD, padx=16, pady=10, highlightbackground=accent, highlightthickness=1)
        c2.pack(fill="both", expand=True, padx=20, pady=(0, 8))

        top_row = tk.Frame(c2, bg=CARD)
        top_row.pack(fill="x")
        tk.Label(top_row, text="2) ألصق أو استورد ملف story_v2.json", bg=CARD, fg=accent, font=("Segoe UI", 10, "bold")).pack(side="right")

        tools = tk.Frame(top_row, bg=CARD)
        tools.pack(side="left")
        tk.Button(tools, text="استيراد ملف .json", command=self.import_json, bg=CARD, fg=CYAN, font=("Segoe UI", 9), relief="solid", bd=1, padx=10, pady=2, cursor="hand2").pack(side="left", padx=(0, 6))
        tk.Button(tools, text="تحميل المثال المرجعي", command=self.load_example, bg=CARD, fg=accent, font=("Segoe UI", 9), relief="solid", bd=1, padx=10, pady=2, cursor="hand2").pack(side="left", padx=(0, 6))
        tk.Button(tools, text="مسح", command=lambda: self.json_box.delete("1.0", "end"), bg=CARD, fg=MUTED, font=("Segoe UI", 9), relief="solid", bd=1, padx=10, pady=2, cursor="hand2").pack(side="left")

        self.json_box = scrolledtext.ScrolledText(
            c2, bg=INPUT_BG, fg=CREAM, insertbackground=GOLD,
            font=("Consolas", 10), relief="flat", wrap="word", height=14, padx=10, pady=8,
        )
        self.json_box.pack(fill="both", expand=True, pady=(8, 8))

        opt_row = tk.Frame(c2, bg=CARD)
        opt_row.pack(fill="x")
        tk.Checkbutton(opt_row, text="تشغيل الفيديو تلقائياً بعد الإنشاء", variable=self.auto_open_var, bg=CARD, fg=CREAM, selectcolor=INPUT_BG, activebackground=CARD, activeforeground=CREAM, font=("Segoe UI", 9)).pack(side="right", padx=(12, 0))
        tk.Checkbutton(opt_row, text="تضمين الموسيقى", variable=self.music_var, bg=CARD, fg=CREAM, selectcolor=INPUT_BG, activebackground=CARD, activeforeground=CREAM, font=("Segoe UI", 9)).pack(side="right", padx=(12, 0))
        tk.Label(opt_row, text="الجودة:", bg=CARD, fg=MUTED, font=("Segoe UI", 9)).pack(side="left", padx=(0, 6))
        ttk.Combobox(opt_row, textvariable=self.quality_var, values=["auto", "480p", "720p", "1080p"], width=8, state="readonly").pack(side="left")
        tk.Button(opt_row, text="مجلد الحفظ", command=self.choose_output_dir, bg=CARD, fg=MUTED, font=("Segoe UI", 9), relief="solid", bd=1, padx=8, pady=2, cursor="hand2").pack(side="left", padx=(10, 0))

        aud_row = tk.Frame(c2, bg=CARD)
        aud_row.pack(fill="x", pady=(6, 0))
        self.audio_info_var = tk.StringVar(value="")
        self._refresh_audio_label()
        tk.Label(aud_row, textvariable=self.audio_info_var, bg=CARD, fg=MUTED, font=("Segoe UI", 9)).pack(side="right")
        tk.Button(aud_row, text="نسخ أسماء الأصوات للنموذج", command=self.copy_audio_names, bg=CARD, fg=GOLD, font=("Segoe UI", 9), relief="solid", bd=1, padx=8, pady=2, cursor="hand2").pack(side="left", padx=(0, 6))
        tk.Button(aud_row, text="مجلد الأصوات (audio)", command=self.choose_audio_dir, bg=CARD, fg=CYAN, font=("Segoe UI", 9), relief="solid", bd=1, padx=8, pady=2, cursor="hand2").pack(side="left")

        # Action row
        act = tk.Frame(self.container, bg=BG, padx=20)
        act.pack(fill="x", pady=(0, 6))
        self.render_btn = tk.Button(act, text="توليد الفيديو الآن (MP4 بدون إنترنت)", command=self.start_render, bg=accent, fg=BG, font=("Segoe UI", 12, "bold"), relief="flat", pady=9, cursor="hand2")
        self.render_btn.pack(fill="x")
        self.progress = ttk.Progressbar(act, orient="horizontal", mode="determinate", maximum=100, style="Gold.Horizontal.TProgressbar")
        self.progress.pack(fill="x", pady=(8, 4))
        self.status_label = tk.Label(act, textvariable=self.status_var, bg=BG, fg=CYAN, font=("Segoe UI", 10), anchor="e")
        self.status_label.pack(fill="x")

        res_row = tk.Frame(self.container, bg=BG, padx=20, pady=6)
        res_row.pack(fill="x")
        self.open_video_btn = tk.Button(res_row, text="تشغيل آخر فيديو", command=self.open_last_video, state="disabled", bg=CYAN, fg=BG, font=("Segoe UI", 10, "bold"), relief="flat", padx=16, pady=6, cursor="hand2")
        self.open_video_btn.pack(side="right", padx=(8, 0))
        tk.Button(res_row, text="فتح مجلد الفيديوهات", command=self.open_output_dir, bg=CARD, fg=GOLD, font=("Segoe UI", 10), relief="solid", bd=1, padx=14, pady=5, cursor="hand2").pack(side="right")

    def copy_skill(self):
        if not self.current_style:
            return
        prompt = build_full_skill_prompt(self.current_style)
        if not prompt:
            messagebox.showerror("خطأ", "ملفات المهارة غير موجودة.")
            return
        self.root.clipboard_clear()
        self.root.clipboard_append(prompt)
        self.root.update()
        self.status_var.set("تم نسخ المهارة الكاملة + المخطط + المثال المرجعي.")
        self.status_label.config(fg=OK_GREEN)

    def save_skill_file(self):
        if not self.current_style:
            return
        prompt = build_full_skill_prompt(self.current_style)
        if not prompt:
            messagebox.showerror("خطأ", "ملفات المهارة غير موجودة.")
            return
        path = filedialog.asksaveasfilename(
            title="حفظ ملف المهارة",
            defaultextension=".md",
            initialfile=f"{self.current_style['id']}_SKILL.md",
            filetypes=[("Markdown", "*.md"), ("Text", "*.txt")],
        )
        if path:
            with open(path, "w", encoding="utf-8") as f:
                f.write(prompt)
            self.status_var.set(f"تم حفظ المهارة في: {os.path.basename(path)}")
            self.status_label.config(fg=OK_GREEN)

    def import_json(self):
        path = filedialog.askopenfilename(title="اختر ملف story_v2.json", filetypes=[("JSON files", "*.json"), ("All files", "*.*")])
        if path:
            try:
                with open(path, "r", encoding="utf-8") as f:
                    text = f.read()
                self.json_box.delete("1.0", "end")
                self.json_box.insert("1.0", text)
                self.status_var.set(f"تم استيراد: {os.path.basename(path)}")
                self.status_label.config(fg=OK_GREEN)
            except Exception as e:
                messagebox.showerror("خطأ", f"تعذّرت قراءة الملف:\n{e}")

    def load_example(self):
        if not self.current_style:
            return
        sid = self.current_style["id"]
        ex = read_resource(os.path.join("styles", sid, "examples", self.current_style["example"]))
        if not ex:
            messagebox.showerror("خطأ", "المثال المرجعي غير موجود.")
            return
        self.json_box.delete("1.0", "end")
        self.json_box.insert("1.0", ex)
        self.status_var.set(f"تم تحميل المثال المرجعي لأسلوب {self.current_style['name']}.")
        self.status_label.config(fg=CYAN)

    def choose_output_dir(self):
        d = filedialog.askdirectory(title="اختر مجلد حفظ الفيديو", initialdir=self.out_dir)
        if d:
            self.out_dir = d
            self.status_var.set(f"مجلد الحفظ: {d}")
            self.status_label.config(fg=CYAN)

    def _refresh_audio_label(self):
        files = audio_mixer.list_audio_files(self.audio_dir)
        if not files:
            self.audio_info_var.set("مجلد الأصوات فارغ (اختياري)")
        else:
            preview = "، ".join(files[:3]) + ("..." if len(files) > 3 else "")
            self.audio_info_var.set(f"أصوات جاهزة ({len(files)}): {preview}")

    def choose_audio_dir(self):
        d = filedialog.askdirectory(title="اختر مجلد ملفات الصوت", initialdir=self.audio_dir)
        if d:
            self.audio_dir = d
            self._refresh_audio_label()
            self.status_var.set(f"مجلد الأصوات: {d}")
            self.status_label.config(fg=CYAN)

    def copy_audio_names(self):
        files = audio_mixer.list_audio_files(self.audio_dir)
        if not files:
            messagebox.showinfo("مجلد الأصوات فارغ", "ضع ملفات الصوت (مثل مطر.mp3 أو راوي.wav) داخل مجلد audio أولاً.")
            return
        msg = "ملفات الصوت المتاحة لدي لاستخدامها داخل قسم audio في story_v2.json (مع تحديد start, end, volume, loop, fade_in, fade_out, effect):\n" + "\n".join(f"- {fn}" for fn in files)
        self.root.clipboard_clear()
        self.root.clipboard_append(msg)
        self.root.update()
        self.status_var.set("تم نسخ أسماء ملفات الصوت — الصقها لنموذج الذكاء الاصطناعي.")
        self.status_label.config(fg=OK_GREEN)

    def start_render(self):
        if self.rendering or not self.current_style:
            return
        raw = self.json_box.get("1.0", "end").strip()
        if not raw:
            messagebox.showwarning("تنبيه", "ألصق أو استورد ملف story_v2.json أولاً.")
            return
        try:
            cfg = json.loads(raw)
        except Exception as e:
            messagebox.showerror("صيغة JSON غير صحيحة", str(e))
            return
        if "scenes" not in cfg or not isinstance(cfg.get("scenes"), list) or not cfg["scenes"]:
            messagebox.showerror("بنية غير مكتملة", "ملف story_v2.json يجب أن يحتوي على قائمة scenes.")
            return

        meta = cfg.setdefault("meta", {})
        if self.quality_var.get() != "auto":
            meta["quality"] = self.quality_var.get()

        slug = "".join(ch if ch.isalnum() or ch in "-_" else "_" for ch in str(meta.get("title", "story")))[:30].strip("_") or "story"
        out_name = f"{self.current_style['id']}_{slug}_{int(time.time())}.mp4"
        os.makedirs(self.out_dir, exist_ok=True)
        out_path = os.path.join(self.out_dir, out_name)

        self.rendering = True
        self.render_btn.config(state="disabled", text="جارٍ التوليد... يرجى الانتظار")
        self.progress["value"] = 0
        self.status_var.set("جارٍ تجهيز المشاهد...")
        self.status_label.config(fg=CYAN)

        renderer = self.current_style["renderer"]
        enable_music = self.music_var.get()

        def worker():
            try:
                def on_prog(pct, label):
                    self.root.after(0, lambda p=pct, l=label: self._update_progress(p, l))

                renderer(cfg, out_path, on_progress=on_prog, enable_music=enable_music, audio_dir=self.audio_dir)
                self.root.after(0, lambda: self._on_render_done(out_path))
            except Exception as exc:
                msg = str(exc)
                self.root.after(0, lambda: self._on_render_error(msg))

        threading.Thread(target=worker, daemon=True).start()

    def _update_progress(self, pct, label):
        self.progress["value"] = max(0, min(100, pct))
        self.status_var.set(f"{pct}% — {label}")

    def _on_render_done(self, out_path):
        self.rendering = False
        self.last_video = out_path
        self.render_btn.config(state="normal", text="توليد الفيديو الآن (MP4 بدون إنترنت)")
        self.progress["value"] = 100
        self.open_video_btn.config(state="normal")
        self.status_var.set(f"تم الحفظ بنجاح: {os.path.basename(out_path)}")
        self.status_label.config(fg=OK_GREEN)
        if self.auto_open_var.get():
            self.open_last_video()

    def _on_render_error(self, msg):
        self.rendering = False
        self.render_btn.config(state="normal", text="توليد الفيديو الآن (MP4 بدون إنترنت)")
        self.status_var.set("فشل التوليد — تحقق من رسالة الخطأ.")
        self.status_label.config(fg=ERR_RED)
        messagebox.showerror("فشل توليد الفيديو", msg)

    def open_last_video(self):
        if self.last_video and os.path.exists(self.last_video):
            try:
                if os.name == "nt":
                    os.startfile(self.last_video)  # type: ignore[attr-defined]
                else:
                    subprocess.Popen(["xdg-open", self.last_video])
            except Exception as e:
                messagebox.showerror("خطأ", str(e))

    def open_output_dir(self):
        os.makedirs(self.out_dir, exist_ok=True)
        try:
            if os.name == "nt":
                os.startfile(self.out_dir)  # type: ignore[attr-defined]
            else:
                subprocess.Popen(["xdg-open", self.out_dir])
        except Exception as e:
            messagebox.showerror("خطأ", str(e))



    def _fetch_catalog_async(self):
        def worker():
            try:
                cat = catalog_client.fetch_catalog(timeout=8)
                self.online_catalog = cat
                win_upd = (cat.get("app_updates") or {}).get("windows") or {}
                if win_upd and catalog_client.is_newer_version(win_upd.get("latest"), catalog_client.APP_VERSION):
                    self.update_info = win_upd
                self.catalog_status = f"متصل بـ Vercel · v{catalog_client.APP_VERSION}"
            except Exception:
                self.catalog_status = f"وضع بدون إنترنت · v{catalog_client.APP_VERSION}"
            if self.current_style is None:
                self.root.after(0, self.show_gallery)
        threading.Thread(target=worker, daemon=True).start()

    def _download_style(self, remote_entry):
        sid = remote_entry.get("id", "")
        self.catalog_status = f"جارٍ تحميل {remote_entry.get('name', sid)}..."
        self.show_gallery()
        def worker():
            try:
                catalog_client.download_and_install_style(remote_entry, self.styles_dir)
                self.catalog_status = f"تم تحديث {remote_entry.get('name', sid)} بنجاح!"
            except Exception as exc:
                msg = str(exc)
                self.root.after(0, lambda: messagebox.showerror("فشل التحميل", msg))
                self.catalog_status = "تعذّر تحميل الأسلوب"
            self.root.after(0, self.show_gallery)
        threading.Thread(target=worker, daemon=True).start()

def main():
    root = tk.Tk()
    StoryLoomDesktopApp(root)
    root.mainloop()


if __name__ == "__main__":
    main()
