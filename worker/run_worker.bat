@echo off
REM StudyNote 워커 실행 (Windows). 사용법: run_worker.bat  또는  run_worker.bat --self-test
setlocal
chcp 65001 >nul
set PYTHONUTF8=1
set PYTHONUNBUFFERED=1
cd /d "%~dp0"

if not exist ".env" (
    echo [경고] .env 파일이 없습니다. .env.example 을 .env 로 복사해서 값을 채우세요.
)

if not exist ".venv\Scripts\python.exe" (
    echo [설치] 가상환경^(.venv^) 생성 중...
    py -3.12 -m venv .venv 2>nul || py -3.11 -m venv .venv 2>nul || python -m venv .venv
    if errorlevel 1 (
        echo [오류] 가상환경을 만들지 못했습니다. Python 3.11 이상이 설치되어 있는지 확인하세요.
        exit /b 1
    )
)

set "VENV_PY=.venv\Scripts\python.exe"

set NEED_INSTALL=0
if not exist ".venv\.requirements.installed" set NEED_INSTALL=1
if exist ".venv\.requirements.installed" (
    fc /b requirements.txt ".venv\.requirements.installed" >nul 2>&1 || set NEED_INSTALL=1
)
if "%NEED_INSTALL%"=="1" (
    echo [설치] 패키지 설치 중...
    "%VENV_PY%" -m pip install --upgrade pip
    "%VENV_PY%" -m pip install -r requirements.txt
    if errorlevel 1 (
        echo [오류] 패키지 설치 실패
        exit /b 1
    )
    copy /y requirements.txt ".venv\.requirements.installed" >nul
)

"%VENV_PY%" worker.py %*
exit /b %errorlevel%
