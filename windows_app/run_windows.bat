@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo === StoryLoom Desktop (Karagoz Paper Puppets v2.0) ===

where python >nul 2>nul
if errorlevel 1 (
    echo Python غير مثبت. يمكنك تحميله من python.org أو استخدام نسخة StoryLoom.exe من GitHub Actions.
    pause
    exit /b 1
)

if not exist ".venv" (
    echo جارٍ تجهيز بيئة محلية معزولة داخل هذا المجلد فقط...
    python -m venv .venv
)

call .venv\Scripts\activate.bat
python -m pip install --upgrade pip >nul 2>nul
python -m pip install -r requirements.txt

python StoryLoom_Desktop.py
pause
