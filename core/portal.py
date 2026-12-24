"""GSB Wi-Fi (wifi.gsb.gov.tr) HTTP & PrimeFaces protocol engine.

Handles:
- Live status & multi-package quota parsing (English and Turkish portal locales)
- Aggressive fail-fast login to /j_spring_security_check
- Max-device ("another device connected") detection & PrimeFaces AJAX kick
  supporting interactive ("ask"), automatic ("auto"), and notify-only ("never") modes
- Graceful PrimeFaces "End Session" / "Oturumu Sonlandır" termination
- Safe credential handling (never posts credentials cross-host; never bypasses CAPTCHA)
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass, field
import html as stdhtml
import random
import re
import ssl
import time
from typing import Any, Callable
from urllib.parse import urljoin, urlparse

from lxml import html as lxml_html
import requests
from requests.adapters import HTTPAdapter
import urllib3

try:
    import truststore
except ImportError:  # pragma: no cover
    truststore = None  # type: ignore[assignment]


BASE_URL = "https://wifi.gsb.gov.tr"
LOGIN_PAGE_URL = f"{BASE_URL}/login.html"
LOGIN_POST_URL = f"{BASE_URL}/j_spring_security_check"
INDEX_URL = f"{BASE_URL}/index.html"

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

_VIEW_STATE_RE = re.compile(
    r'name=["\']javax\.faces\.ViewState["\'][^>]*value=["\']([^"\']+)["\']',
    re.IGNORECASE,
)
_VIEW_STATE_ALT_RE = re.compile(
    r'value=["\']([^"\']+)["\'][^>]*name=["\']javax\.faces\.ViewState["\']',
    re.IGNORECASE,
)
_PRIMEFACES_AB_RE = re.compile(
    r"""PrimeFaces\.ab\(\{[^}]*?s\s*:\s*["']([^"']+)["']""",
    re.IGNORECASE | re.DOTALL,
)
_REDIRECT_XML_RE = re.compile(r'<redirect\s+url="([^"]+)"', re.IGNORECASE)

CAPTCHA_MARKERS = (
    "captcha",
    "recaptcha",
    "doğrulama kodu",
    "dogrulama kodu",
    "güvenlik kodu",
    "guvenlik kodu",
    "tek kullanımlık şifre",
)

SURVEY_PHRASES = (
    "anketi tamamla",
    "ankete katıl",
    "ankete katil",
    "memnuniyet anketi",
    "değerlendirme anketi",
    "degerlendirme anketi",
    "zorunlu anket",
    "anket formu",
    "soruları yanıtla",
    "sorulari yanitla",
)

MAX_DEVICE_MARKERS = (
    "maksimum cihaz hakkı dolu",
    "maksimum cihaz hakki dolu",
    "maksimum giriş sayısına ulaştınız",
    "maksimum giris sayisina ulastiniz",
    "maximum device",
    "maximum login",
    "maksimumcihazhakkidolu",
    "oturum sonlandır",
)

INVALID_CRED_MARKERS = (
    "kullanıcı adı veya şifre hatalı",
    "kullanici adi veya sifre hatali",
    "invalid username or password",
    "bad credentials",
    "hatalı şifre",
    "hatali sifre",
    "kimlik doğrulama başarısız",
    "login_error",
)

KICK_BUTTON_LABELS = (
    "sonlandır",
    "sonlandir",
    "durdur",
    "end session",
    "terminate",
    "disconnect",
    "servisi durdur",
    "oturumu sonlandır",
    "oturumu sonlandir",
)


@dataclass
class QuotaPackage:
    package_type: str
    total_mb: float
    remaining_mb: float
    used_mb: float
    percent_remaining: float
    percent_used: float
    start_date: str = ""
    end_date: str = ""
    remaining_time: str = ""
    remaining_days_float: float | None = None
    daily_budget_mb: float | None = None

    def to_dict(self) -> dict[str, Any]:
        return {
            "package_type": self.package_type,
            "total_mb": round(self.total_mb, 2),
            "remaining_mb": round(self.remaining_mb, 2),
            "used_mb": round(self.used_mb, 2),
            "percent_remaining": round(self.percent_remaining, 1),
            "percent_used": round(self.percent_used, 1),
            "start_date": self.start_date,
            "end_date": self.end_date,
            "remaining_time": self.remaining_time,
            "remaining_days": round(self.remaining_days_float, 2) if self.remaining_days_float else None,
            "daily_budget_mb": round(self.daily_budget_mb, 1) if self.daily_budget_mb else None,
        }


@dataclass
class PortalStatus:
    reachable: bool
    authenticated: bool
    owner_name: str = ""
    session_time_text: str = ""
    session_seconds: int = 0
    login_time: str = ""
    portal_version: str = ""
    packages: list[QuotaPackage] = field(default_factory=list)
    fetched_at: float = field(default_factory=time.time)
    error: str = ""

    def primary_package(self) -> QuotaPackage | None:
        if not self.packages:
            return None
        for pkg in self.packages:
            low = pkg.package_type.lower()
            if low in ("total", "toplam", "genel", "ana paket", "genel kota"):
                return pkg
        # Fallback to the largest package
        return max(self.packages, key=lambda p: p.total_mb)

    def social_package(self) -> QuotaPackage | None:
        for pkg in self.packages:
            low = pkg.package_type.lower()
            if "social" in low or "sosyal" in low:
                return pkg
        return None

    def to_dict(self) -> dict[str, Any]:
        primary = self.primary_package()
        social = self.social_package()
        return {
            "reachable": self.reachable,
            "authenticated": self.authenticated,
            "owner_name": self.owner_name,
            "session_time_text": self.session_time_text,
            "session_seconds": self.session_seconds,
            "login_time": self.login_time,
            "portal_version": self.portal_version,
            "packages": [p.to_dict() for p in self.packages],
            "primary": primary.to_dict() if primary else None,
            "social": social.to_dict() if social else None,
            "fetched_at": self.fetched_at,
            "error": self.error,
        }


@dataclass
class PendingKickContext:
    """Holds live session + parsed max-device form so user can confirm kicking another device."""
    session: requests.Session
    action_url: str
    referer_url: str
    form_name: str
    source_id: str
    button_name: str
    view_state: str
    hidden_inputs: dict[str, str]
    device_summary: str
    created_at: float = field(default_factory=time.time)
    tc: str = ""
    password: str = ""


@dataclass
class LoginResult:
    status: str  # "connected" | "already_connected" | "needs_kick_confirmation" | "other_device_connected" | "invalid_credentials" | "captcha_required" | "unreachable" | "error"
    message: str
    attempts: int = 0
    kicked_other_device: bool = False
    portal_status: PortalStatus | None = None
    pending_kick: PendingKickContext | None = None
    device_summary: str = ""


def _clean_text(s: str) -> str:
    s = stdhtml.unescape(s or "").replace("\u00a0", " ")
    return " ".join(s.split()).strip()


def _normalize_label(s: str) -> str:
    return _clean_text(s).lower().replace("\u0307", "").rstrip(":").strip()


def parse_number(raw: str) -> float | None:
    s = _clean_text(raw)
    is_gb = bool(re.search(r"\bgb\s*$", s, flags=re.IGNORECASE))
    s = re.sub(r"\s*(?:mb|gb)\s*$", "", s, flags=re.IGNORECASE).replace(" ", "").strip()
    if not s:
        return None
    if "," in s and "." in s:
        if s.rfind(",") > s.rfind("."):
            s = s.replace(".", "").replace(",", ".")
        else:
            s = s.replace(",", "")
    elif "," in s:
        s = s.replace(",", ".")
    try:
        val = float(s)
        if val < 0:
            return None
        return val * 1024.0 if is_gb else val
    except ValueError:
        return None


def parse_duration_seconds(raw: str) -> int:
    """Parse '0 Day 2 h 15 m 40 s', '15 Gün 23 s 36 dk 24 sn', or '01:15:30' into seconds."""
    text = _clean_text(raw).lower().replace("\u0307", "")
    if not text:
        return 0
    is_turkish = any(tok in text for tok in ("gün", "gun", "gn", "saat", "sa", "dk", "dakika", "sn", "saniye"))
    days = hours = mins = secs = 0
    m = re.search(r"(\d+)\s*(?:days?|gün|gun|gn\b|d\b)", text)
    if m:
        days = int(m.group(1))
    if is_turkish:
        m = re.search(r"(\d+)\s*(?:saat|sa\b|s\b)", text)
        if m:
            hours = int(m.group(1))
        m = re.search(r"(\d+)\s*(?:dakika|dk\b)", text)
        if m:
            mins = int(m.group(1))
        m = re.search(r"(\d+)\s*(?:saniye|sn\b)", text)
        if m:
            secs = int(m.group(1))
    else:
        m = re.search(r"(\d+)\s*(?:hours?|hr\b|h\b)", text)
        if m:
            hours = int(m.group(1))
        m = re.search(r"(\d+)\s*(?:mins?|minutes?|m\b)", text)
        if m:
            mins = int(m.group(1))
        m = re.search(r"(\d+)\s*(?:secs?|seconds?|s\b)", text)
        if m:
            secs = int(m.group(1))
    total = days * 86400 + hours * 3600 + mins * 60 + secs
    if total > 0:
        return total
    m_hms = re.search(r"\b(\d{1,3}):(\d{2})(?::(\d{2}))?\b", text)
    if m_hms:
        p1, p2, p3 = int(m_hms.group(1)), int(m_hms.group(2)), m_hms.group(3)
        return p1 * 3600 + p2 * 60 + int(p3) if p3 is not None else p1 * 60 + p2
    return 0


_XML_DECL_RE = re.compile(r"^\s*<\?xml[^>]*\?>", re.IGNORECASE)


def _parse_html_doc(page_html: str):
    """Safely parse XHTML/HTML strings (stripping XML encoding declarations that lxml rejects on str)."""
    cleaned = _XML_DECL_RE.sub("", page_html or "", count=1)
    return lxml_html.fromstring(cleaned)


def extract_view_state(page_html: str) -> str:
    m = _VIEW_STATE_RE.search(page_html) or _VIEW_STATE_ALT_RE.search(page_html)
    return stdhtml.unescape(m.group(1)) if m else ""


def _same_host(url_a: str, url_b: str = BASE_URL) -> bool:
    try:
        pa, pb = urlparse(url_a), urlparse(url_b)
        return pa.scheme == "https" and pa.hostname is not None and pa.hostname.lower() == (pb.hostname or "").lower()
    except Exception:
        return False


def _resolve_url(path: str) -> str:
    return urljoin(f"{BASE_URL}/", stdhtml.unescape(path or "/"))


def page_has_login_form(page_html: str) -> bool:
    low = page_html.lower()
    return ("j_spring_security_check" in low) or ('name="j_username"' in low) or ("name='j_username'" in low)


def page_has_captcha(page_html: str) -> bool:
    low = page_html.lower()
    # Ignore PrimeFaces unused captcha script include on login.html!
    cleaned = re.sub(r"<script[^>]*>.*?</script>", " ", low, flags=re.DOTALL)
    cleaned = re.sub(r"<head[^>]*>.*?</head>", " ", cleaned, flags=re.DOTALL)
    return any(marker in cleaned for marker in CAPTCHA_MARKERS)


def page_has_survey(page_html: str, location: str = "") -> bool:
    """Detect mandatory GSB survey interstitials without false positives on index.html announcements."""
    if not page_html and not location:
        return False
    low_raw = (page_html or "").lower()
    if page_has_login_form(page_html) or looks_like_max_device(page_html, location) or page_has_captcha(page_html):
        return False
    # Never trigger on authenticated quota index page even if announcements mention "anket"
    if "mainpanel:kota" in low_raw or "servisupdateform" in low_raw:
        return False
    if location:
        try:
            path = urlparse(location).path.lower()
            if "anket" in path or "survey" in path:
                return True
        except Exception:
            pass
    cleaned = re.sub(r"<script[^>]*>.*?</script>", " ", low_raw, flags=re.DOTALL)
    cleaned = re.sub(r"<head[^>]*>.*?</head>", " ", cleaned, flags=re.DOTALL)
    cleaned = cleaned.replace("\u0307", "")
    if "<form" not in cleaned:
        return False
    if any(p in cleaned for p in SURVEY_PHRASES):
        return True
    if "anket" in cleaned and any(w in cleaned for w in ("gönder", "gonder", "kaydet", "tamamla", "oyla", "devam")):
        return True
    return False


def looks_like_max_device(page_html: str, location: str = "") -> bool:
    loc_low = (location or "").lower()
    if "maksimumcihazhakkidolu" in loc_low or "maxdevice" in loc_low:
        return True
    low = page_html.lower()
    if "maksimumcihazhakkidolu" in low:
        return True
    if "maksimum cihaz hakkı dolu" in low or "maksimum cihaz hakki dolu" in low:
        return True
    if "maksimum giriş sayısına ulaştınız" in low or "maksimum giris sayisina ulastiniz" in low:
        return True
    if "maximum device" in low or "maximum number of" in low:
        return True
    return False


def parse_index_page(page_html: str) -> PortalStatus:
    """Parse live GSB Wi-Fi v4.0.5 index.html into structured quota & session data."""
    if not page_html or page_has_login_form(page_html):
        return PortalStatus(reachable=True, authenticated=False)

    try:
        doc = _parse_html_doc(page_html)
    except Exception as exc:
        return PortalStatus(reachable=True, authenticated=False, error=f"HTML ayrıştırma hatası: {exc}")

    # Verify this is actually the authenticated main page (has quota form or servisUpdateForm)
    has_kota = doc.xpath('//*[@id="mainPanel:kota"] | //*[@id="servisUpdateForm"]')
    if not has_kota:
        return PortalStatus(reachable=True, authenticated=False)

    # Owner name: <span class="myinfo">FULL NAME</span>
    owner_name = ""
    for span in doc.xpath('//span[contains(@class,"myinfo") and not(contains(@class,"myinfosmall")) and not(contains(@class,"myinfoDuyuru"))]'):
        txt = _clean_text(span.text_content())
        if txt and not txt.lower().startswith("welcome") and not txt.lower().startswith("hoş"):
            owner_name = txt
            break

    # Portal version
    portal_version = ""
    for span in doc.xpath('//span[contains(@class,"myinfosmall")]'):
        txt = _clean_text(span.text_content())
        if re.match(r"^\d+\.\d+\.\d+", txt):
            portal_version = txt
            break

    # Extract all td cells in document order for robust TR/EN label-value parsing
    cells = [_clean_text(td.text_content()) for td in doc.xpath("//td")]
    session_time_text = ""
    login_time = ""
    packages: list[QuotaPackage] = []

    current: dict[str, Any] | None = None

    def _flush() -> None:
        nonlocal current
        if not current:
            return
        total = current.get("total_mb")
        rem = current.get("remaining_mb")
        if total is not None and rem is not None:
            used = max(0.0, total - rem)
            pct_rem = (rem / total * 100.0) if total > 0 else 0.0
            pct_used = max(0.0, min(100.0, 100.0 - pct_rem))
            rem_secs = parse_duration_seconds(current.get("remaining_time", ""))
            rem_days = (rem_secs / 86400.0) if rem_secs > 0 else None
            daily = (rem / max(rem_days, 0.25)) if (rem_days and rem_days > 0) else None
            packages.append(
                QuotaPackage(
                    package_type=current.get("package_type", "Genel"),
                    total_mb=total,
                    remaining_mb=rem,
                    used_mb=used,
                    percent_remaining=pct_rem,
                    percent_used=pct_used,
                    start_date=current.get("start_date", ""),
                    end_date=current.get("end_date", ""),
                    remaining_time=current.get("remaining_time", ""),
                    remaining_days_float=rem_days,
                    daily_budget_mb=daily,
                )
            )
        current = None

    for i, cell in enumerate(cells):
        label = _normalize_label(cell)
        val = cells[i + 1] if i + 1 < len(cells) else ""

        if label in ("session time", "oturum süresi", "oturum suresi"):
            session_time_text = val
        elif label in ("login time", "login zamanı", "login zamani", "giriş zamanı", "giris zamani", "giriş saati"):
            login_time = val
        elif label in ("package type", "paket tipi", "kota tipi", "paket adı", "paket adi", "tarife"):
            _flush()
            current = {"package_type": val or "Genel"}
        elif label in ("total quota (mb)", "total quota (gb)", "total quota", "toplam kota (mb)", "toplam kota (gb)", "toplam kota"):
            if current is None:
                current = {"package_type": "Genel"}
            n = parse_number(val)
            if n is not None:
                current["total_mb"] = n
        elif label in (
            "total remaining quota (mb)",
            "total remaining quota (gb)",
            "total remaining quota",
            "remaining quota (mb)",
            "remaining quota (gb)",
            "remaining quota",
            "toplam kalan kota (mb)",
            "toplam kalan kota (gb)",
            "toplam kalan kota",
            "kalan kota (mb)",
            "kalan kota (gb)",
            "kalan kota",
        ):
            if current is None:
                current = {"package_type": "Genel"}
            n = parse_number(val)
            if n is not None:
                current["remaining_mb"] = n
        elif current is not None:
            if label in ("start date", "başlangıç tarihi", "baslangic tarihi"):
                current["start_date"] = val
            elif label in ("expiration date", "end date", "sona erme tarihi", "son erme tarihi", "bitiş tarihi", "bitis tarihi"):
                current["end_date"] = val
            elif label in ("remaining quota time", "remaining time", "kalan kota zamanı", "kalan kota zamani", "kalan süre", "kalan sure"):
                current["remaining_time"] = val

    _flush()

    return PortalStatus(
        reachable=True,
        authenticated=True,
        owner_name=owner_name,
        session_time_text=session_time_text,
        session_seconds=parse_duration_seconds(session_time_text),
        login_time=login_time,
        portal_version=portal_version,
        packages=packages,
    )


def parse_max_device_form(
    session: requests.Session,
    page_html: str,
    referer_url: str,
    tc: str = "",
    password: str = "",
) -> PendingKickContext | None:
    """Extract PrimeFaces kick form parameters & any active-device metadata from max-device page."""
    view_state = extract_view_state(page_html)
    try:
        doc = _parse_html_doc(page_html)
    except Exception:
        return None

    target_form = None
    target_btn = None

    for form in doc.xpath("//form"):
        action = (form.get("action") or "").lower()
        if "locale" in action or "locale" in (form.get("id") or "").lower():
            continue
        buttons = form.xpath(".//button | .//input[@type='submit']")
        for btn in buttons:
            btn_text = _clean_text(btn.text_content() or btn.get("value") or "").lower()
            if any(lbl in btn_text for lbl in KICK_BUTTON_LABELS):
                target_form = form
                target_btn = btn
                break
        if target_form is not None:
            break

    # Fallback: any form targeting maksimumCihazHakkiDolu
    if target_form is None:
        for form in doc.xpath("//form"):
            action = (form.get("action") or "").lower()
            if "maksimumcihaz" in action or "maxdevice" in action:
                target_form = form
                btns = form.xpath(".//button")
                target_btn = btns[0] if btns else None
                break

    if target_form is None:
        return None

    action_raw = target_form.get("action") or "/maksimumCihazHakkiDolu.html"
    action_url = _resolve_url(action_raw)
    if not _same_host(action_url):
        return None

    form_name = target_form.get("name") or target_form.get("id") or ""
    source_id = ""
    button_name = ""

    if target_btn is not None:
        source_id = target_btn.get("id") or ""
        button_name = target_btn.get("name") or source_id
        if not source_id:
            onclick = target_btn.get("onclick") or ""
            m = _PRIMEFACES_AB_RE.search(onclick)
            if m:
                source_id = m.group(1)

    if not source_id:
        form_str = lxml_html.tostring(target_form, encoding="unicode")
        m = _PRIMEFACES_AB_RE.search(form_str)
        if m:
            source_id = m.group(1)

    if not source_id:
        return None

    hidden_inputs: dict[str, str] = {}
    for inp in target_form.xpath(".//input[@type='hidden']"):
        nm = inp.get("name")
        if nm:
            hidden_inputs[nm] = inp.get("value") or ""

    if not view_state:
        view_state = hidden_inputs.get("javax.faces.ViewState", "")

    # Try to extract helpful human summary (e.g. IP/MAC/time if GSB lists active devices)
    summary_parts: list[str] = []
    for row in doc.xpath("//table//tr"):
        row_txt = _clean_text(row.text_content())
        if row_txt and len(row_txt) < 160 and any(
            k in row_txt.lower() for k in ("ip", "mac", "cihaz", "device", "oturum", "giriş", "202", ":")
        ):
            if not any(lbl in row_txt.lower() for lbl in ("sonlandır", "sonlandir", "end session")):
                summary_parts.append(row_txt)
    device_summary = " • ".join(summary_parts[:3]) if summary_parts else "Hesabınızda şu anda başka bir cihazda aktif oturum bulunuyor."

    return PendingKickContext(
        session=session,
        action_url=action_url,
        referer_url=referer_url,
        form_name=form_name,
        source_id=source_id,
        button_name=button_name or source_id,
        view_state=view_state,
        hidden_inputs=hidden_inputs,
        device_summary=device_summary,
        tc=tc,
        password=password,
    )


def find_end_session_params(page_html: str) -> tuple[str, str, str, str] | None:
    """Locate (action_url, form_name, source_id, view_state) for End Session on /index.html."""
    view_state = extract_view_state(page_html)
    if not view_state:
        return None
    try:
        doc = _parse_html_doc(page_html)
    except Exception:
        return None

    forms = doc.xpath('//form[@id="servisUpdateForm" or @name="servisUpdateForm"]')
    if not forms:
        return None
    form = forms[0]
    action_url = _resolve_url(form.get("action") or "/index.html")
    if not _same_host(action_url):
        return None
    form_name = form.get("name") or form.get("id") or "servisUpdateForm"

    # Prefer explicit End Session / Oturumu Sonlandır label match, fallback to known j_idt127
    source_id = ""
    for btn in form.xpath(".//button"):
        txt = _clean_text(btn.text_content()).lower()
        bid = btn.get("id") or ""
        if any(k in txt for k in ("end session", "oturumu sonlandır", "oturumu sonlandir", "çıkış", "cikis", "logout")):
            source_id = bid
            break
    if not source_id:
        for btn in form.xpath(".//button"):
            bid = btn.get("id") or ""
            if bid == "servisUpdateForm:j_idt127":
                source_id = bid
                break
    if not source_id:
        return None
    return action_url, form_name, source_id, view_state


class _TrustStoreHTTPAdapter(HTTPAdapter):
    """HTTPAdapter that validates TLS against the native OS certificate store (handles AIA intermediates)."""

    def init_poolmanager(self, *args: Any, **kwargs: Any) -> Any:
        if truststore is not None:
            kwargs["ssl_context"] = truststore.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        return super().init_poolmanager(*args, **kwargs)


class GSBPortalClient:
    """High-level GSB Wi-Fi client with fail-fast login, live quota, kick & logout."""

    def __init__(self, verify_ssl: bool = True, log_cb: Callable[[str, str], None] | None = None) -> None:
        self.verify_ssl = verify_ssl
        self._log_cb = log_cb

    def _log(self, level: str, msg: str) -> None:
        if self._log_cb:
            self._log_cb(level, msg)

    def _new_session(self) -> requests.Session:
        s = requests.Session()
        https_adapter = _TrustStoreHTTPAdapter(pool_connections=4, pool_maxsize=4) if self.verify_ssl else HTTPAdapter(pool_connections=4, pool_maxsize=4)
        s.mount("https://", https_adapter)
        s.mount("http://", HTTPAdapter(pool_connections=4, pool_maxsize=4))
        s.headers.update({
            "User-Agent": USER_AGENT,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "tr-TR,tr;q=0.9,en-US;q=0.7,en;q=0.5",
            "Connection": "keep-alive",
        })
        return s

    def _request(self, session: requests.Session, method: str, url: str, **kwargs: Any) -> requests.Response:
        if not _same_host(url):
            raise ValueError(f"Güvenlik engeli: izin verilmeyen hedef host ({url})")
        verify = kwargs.setdefault("verify", self.verify_ssl)
        if verify is False:
            urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)
        return session.request(method, url, **kwargs)

    def fetch_status(self, timeout: float = 6.0) -> PortalStatus:
        """Query https://wifi.gsb.gov.tr/ to inspect live session & quota without modifying state."""
        session = self._new_session()
        try:
            resp = self._request(session, "GET", f"{BASE_URL}/", timeout=timeout, allow_redirects=True)
            if not _same_host(resp.url):
                return PortalStatus(reachable=False, authenticated=False, error="Portal farklı bir adrese yönlendirdi.")
            if resp.status_code >= 400:
                return PortalStatus(reachable=True, authenticated=False, error=f"HTTP {resp.status_code}")
            parsed = parse_index_page(resp.text)
            if not parsed.authenticated and page_has_survey(resp.text or "", resp.url):
                return PortalStatus(
                    reachable=True,
                    authenticated=False,
                    error="SURVEY_REQUIRED: GSB portalı zorunlu anket doldurmanızı istiyor.",
                )
            return parsed
        except requests.exceptions.SSLError:
            return PortalStatus(
                reachable=False,
                authenticated=False,
                error="GSB portalının SSL sertifikası doğrulanamadı (sahte ağ veya cihaz saati hatası olabilir).",
            )
        except requests.exceptions.Timeout:
            return PortalStatus(reachable=False, authenticated=False, error="GSB portalı zaman aşımına uğradı.")
        except requests.RequestException as exc:
            return PortalStatus(reachable=False, authenticated=False, error=f"GSB portalına erişilemiyor: {exc.__class__.__name__}")

    def execute_kick(self, ctx: PendingKickContext, timeout: float = 12.0) -> tuple[bool, str]:
        """Submit the PrimeFaces AJAX 'Sonlandır' request on maksimumCihazHakkiDolu.html."""
        payload: dict[str, str] = {
            "javax.faces.partial.ajax": "true",
            "javax.faces.partial.execute": "@all",
            "javax.faces.partial.render": "@all",
            "javax.faces.source": ctx.source_id,
            ctx.button_name: ctx.button_name,
        }
        for k, v in ctx.hidden_inputs.items():
            payload.setdefault(k, v)
        if ctx.view_state:
            payload["javax.faces.ViewState"] = ctx.view_state
        if ctx.form_name:
            payload.setdefault(ctx.form_name, ctx.form_name)

        try:
            resp = self._request(
                ctx.session,
                "POST",
                ctx.action_url,
                data=payload,
                allow_redirects=False,
                timeout=timeout,
                headers={
                    "Content-Type": "application/x-www-form-urlencoded",
                    "Faces-Request": "partial/ajax",
                    "X-Requested-With": "XMLHttpRequest",
                    "Accept": "application/xml, text/xml, */*; q=0.01",
                    "Referer": ctx.referer_url,
                    "Origin": BASE_URL,
                },
            )
            body = resp.text or ""
            self._log("info", f"Diğer cihaz sonlandırma isteği gönderildi (HTTP {resp.status_code}).")
            m = _REDIRECT_XML_RE.search(body)
            if m:
                red_url = _resolve_url(m.group(1))
                if _same_host(red_url):
                    try:
                        self._request(ctx.session, "GET", red_url, allow_redirects=True, timeout=timeout)
                    except requests.RequestException:
                        pass
                return True, "Diğer cihazın oturumu sonlandırıldı."
            if resp.status_code < 400 and "<error" not in body.lower():
                return True, "Diğer cihazın oturumu sonlandırıldı."
            return False, f"Oturum sonlandırma sunucu tarafından reddedildi (HTTP {resp.status_code})."
        except requests.RequestException as exc:
            return False, f"Oturum sonlandırma ağ hatası: {exc.__class__.__name__}"

    def _fetch_login_page_race(self, timeout_pair: tuple[float, float]) -> tuple[requests.Session, requests.Response] | None:
        """During evening congestion, race 2 clean GET /login.html requests; first healthy response wins."""
        def _probe() -> tuple[requests.Session, requests.Response]:
            sess = self._new_session()
            resp = self._request(sess, "GET", LOGIN_PAGE_URL, timeout=timeout_pair, allow_redirects=True)
            return sess, resp

        pool = ThreadPoolExecutor(max_workers=2)
        futs = [pool.submit(_probe), pool.submit(_probe)]
        winner = None
        ssl_exc: requests.exceptions.SSLError | None = None
        try:
            for fut in as_completed(futs, timeout=sum(timeout_pair) + 1.0):
                try:
                    sess, resp = fut.result()
                    if resp.status_code < 500:
                        winner = (sess, resp)
                        break
                    sess.close()
                except requests.exceptions.SSLError as exc:
                    ssl_exc = exc
                    break
                except Exception:
                    continue
        except Exception:
            pass
        finally:
            pool.shutdown(wait=False, cancel_futures=True)
        if winner is None and ssl_exc is not None:
            raise ssl_exc
        return winner

    def login(
        self,
        tc: str,
        password: str,
        other_device_policy: str = "ask",
        max_retries: int = 6,
        peak_hour_mode: bool = True,
        progress_cb: Callable[[str], None] | None = None,
    ) -> LoginResult:
        """Authenticate against wifi.gsb.gov.tr with adaptive timeouts, ViewState bypass fallback, and max-device handling."""
        tc = (tc or "").strip()
        password = (password or "").strip()
        if not tc or not password:
            return LoginResult(status="invalid_credentials", message="TC Kimlik veya şifre eksik.")

        def _prog(msg: str) -> None:
            self._log("info", msg)
            if progress_cb:
                progress_cb(msg)

        kicked_already = False
        kick_cycles = 0
        consecutive_get_timeouts = 0
        total_attempts = max(1, max_retries)

        for attempt in range(1, total_attempts + 1):
            # Adaptive connect/read timeout: fail-fast on early attempts, wider read window later
            conn_t = 2.5 if attempt <= 2 else min(4.5, 2.5 + 0.5 * (attempt - 2))
            read_t = 4.0 if attempt <= 2 else min(8.0, 4.0 + 1.0 * (attempt - 2))
            timeout_pair = (conn_t, read_t)

            session = self._new_session()
            try:
                view_state = ""
                skip_get_login = peak_hour_mode and consecutive_get_timeouts >= 2

                if not skip_get_login:
                    _prog(f"Portal kapısı açılıyor (Deneme {attempt}/{total_attempts})…")
                    if peak_hour_mode and attempt >= 2:
                        raced = self._fetch_login_page_race(timeout_pair)
                        if raced is not None:
                            session.close()
                            session, get_resp = raced
                        else:
                            raise requests.exceptions.Timeout("Race GET timed out")
                    else:
                        get_resp = self._request(session, "GET", LOGIN_PAGE_URL, timeout=timeout_pair, allow_redirects=True)

                    consecutive_get_timeouts = 0

                    if not page_has_login_form(get_resp.text):
                        parsed = parse_index_page(get_resp.text)
                        if parsed.authenticated:
                            return LoginResult(
                                status="already_connected",
                                message="GSB Wi-Fi oturumunuz zaten aktif.",
                                attempts=attempt,
                                portal_status=parsed,
                            )

                    if page_has_captcha(get_resp.text):
                        return LoginResult(
                            status="captcha_required",
                            message="GSB portalı güvenlik doğrulaması (CAPTCHA) istedi. Lütfen tarayıcıdan tamamlayın.",
                            attempts=attempt,
                        )

                    view_state = extract_view_state(get_resp.text)
                else:
                    _prog(f"Yoğun saat doğrudan giriş deneniyor (Deneme {attempt}/{total_attempts})…")

                payload = {
                    "j_username": tc,
                    "j_password": password,
                    "submit": "Giriş",
                }
                if view_state:
                    payload["javax.faces.ViewState"] = view_state

                _prog(f"Kimlik doğrulama gönderiliyor (Deneme {attempt}/{total_attempts})…")
                post_resp = self._request(
                    session,
                    "POST",
                    LOGIN_POST_URL,
                    data=payload,
                    allow_redirects=False,
                    timeout=timeout_pair,
                    headers={
                        "Content-Type": "application/x-www-form-urlencoded",
                        "Referer": LOGIN_PAGE_URL,
                        "Origin": BASE_URL,
                    },
                )

                raw_loc = post_resp.headers.get("Location", "")
                target_url = _resolve_url(raw_loc) if raw_loc else ""
                body = post_resp.text or ""

                if target_url and not _same_host(target_url):
                    return LoginResult(
                        status="error",
                        message="Portal beklenmeyen harici bir adrese yönlendirdi (güvenlik nedeniyle durduruldu).",
                        attempts=attempt,
                    )

                # Inspect redirect target if POST returned 302
                if 300 <= post_resp.status_code < 400 and target_url:
                    low_loc = target_url.lower()
                    if any(m in low_loc for m in ("error", "fail", "hata", "denied")):
                        return LoginResult(
                            status="invalid_credentials",
                            message="TC Kimlik numarası veya şifre hatalı.",
                            attempts=attempt,
                        )
                    follow = self._request(session, "GET", target_url, allow_redirects=True, timeout=6.0)
                    body = follow.text or ""
                    final_url = follow.url
                else:
                    final_url = post_resp.url

                # Case 1: CAPTCHA
                if page_has_captcha(body):
                    return LoginResult(
                        status="captcha_required",
                        message="GSB portalı doğrulama (CAPTCHA) istedi. Tarayıcı üzerinden giriş yapın.",
                        attempts=attempt,
                    )

                # Case 2: Max device limit reached ("another device connected")
                if looks_like_max_device(body, target_url or final_url):
                    pending = parse_max_device_form(
                        session=session,
                        page_html=body,
                        referer_url=target_url or final_url or f"{BASE_URL}/maksimumCihazHakkiDolu.html",
                        tc=tc,
                        password=password,
                    )
                    summary = pending.device_summary if pending else "Başka bir cihazda aktif oturum var."

                    if other_device_policy == "never":
                        return LoginResult(
                            status="other_device_connected",
                            message="Hesabınızda başka bir cihaz bağlı. Ayar gereği oturum sonlandırılmadı.",
                            attempts=attempt,
                            device_summary=summary,
                        )

                    if other_device_policy == "ask":
                        if pending is None:
                            return LoginResult(
                                status="other_device_connected",
                                message="Başka bir cihaz bağlı ancak sonlandırma formu sayfada bulunamadı.",
                                attempts=attempt,
                                device_summary=summary,
                            )
                        return LoginResult(
                            status="needs_kick_confirmation",
                            message="Başka bir cihaz bağlı. Oturumu sonlandırmak için onayınız bekleniyor.",
                            attempts=attempt,
                            pending_kick=pending,
                            device_summary=summary,
                        )

                    # other_device_policy == "auto"
                    if pending is None or kick_cycles >= 2:
                        return LoginResult(
                            status="other_device_connected",
                            message="Diğer cihazın oturumu otomatik olarak sonlandırılamadı.",
                            attempts=attempt,
                            device_summary=summary,
                        )
                    kick_cycles += 1
                    _prog("Başka cihazda açık oturum bulundu, otomatik sonlandırılıyor…")
                    ok, kick_msg = self.execute_kick(pending)
                    if not ok:
                        return LoginResult(
                            status="error",
                            message=kick_msg,
                            attempts=attempt,
                        )
                    kicked_already = True
                    _prog("Eski oturum kapatıldı, RADIUS serbest kalması bekleniyor…")
                    time.sleep(1.5)
                    continue

                # Case 3: Invalid credentials
                low_body = body.lower()
                if any(m in low_body for m in INVALID_CRED_MARKERS):
                    return LoginResult(
                        status="invalid_credentials",
                        message="TC Kimlik numarası veya şifre hatalı.",
                        attempts=attempt,
                    )

                # Case 4: Success! Check parsed index page
                parsed = parse_index_page(body)
                if parsed.authenticated:
                    msg = (
                        "Diğer cihaz çıkarıldı ve GSB Wi-Fi bağlantısı kuruldu!"
                        if kicked_already
                        else "GSB Wi-Fi bağlantısı başarıyla kuruldu!"
                    )
                    return LoginResult(
                        status="connected",
                        message=msg,
                        attempts=attempt,
                        kicked_other_device=kicked_already,
                        portal_status=parsed,
                    )

                if page_has_survey(body, target_url or final_url):
                    return LoginResult(
                        status="survey_required",
                        message="GSB portalı giriş öncesi zorunlu anket doldurmanızı istiyor. Tarayıcıda portalı açıp anketi tamamladıktan sonra tekrar bağlanın.",
                        attempts=attempt,
                    )

                # Fallback check: fetch /index.html directly to verify if login actually succeeded
                verify_resp = self._request(session, "GET", INDEX_URL, allow_redirects=True, timeout=5.0)
                parsed_verify = parse_index_page(verify_resp.text)
                if parsed_verify.authenticated:
                    msg = (
                        "Diğer cihaz çıkarıldı ve GSB Wi-Fi bağlantısı kuruldu!"
                        if kicked_already
                        else "GSB Wi-Fi bağlantısı başarıyla kuruldu!"
                    )
                    return LoginResult(
                        status="connected",
                        message=msg,
                        attempts=attempt,
                        kicked_other_device=kicked_already,
                        portal_status=parsed_verify,
                    )

                if page_has_survey(verify_resp.text, verify_resp.url):
                    return LoginResult(
                        status="survey_required",
                        message="GSB portalı giriş öncesi zorunlu anket doldurmanızı istiyor. Tarayıcıda portalı açıp anketi tamamladıktan sonra tekrar bağlanın.",
                        attempts=attempt,
                    )

                if page_has_login_form(verify_resp.text) and "giriş" in low_body and attempt >= 2:
                    # Sometimes wrong credentials silently bounce back to login.html
                    self._log("warn", f"Deneme {attempt}: Portal login ekranına geri döndü.")

            except requests.exceptions.SSLError:
                self._log("error", "SSL sertifikası doğrulanamadı — güvenlik nedeniyle giriş durduruldu, şifre gönderilmedi.")
                return LoginResult(
                    status="ssl_error",
                    message="GSB portalının SSL sertifikası doğrulanamadı (sahte Wi-Fi ağı veya cihaz saati hatası olabilir). Güvenlik nedeniyle şifreniz gönderilmedi.",
                    attempts=attempt,
                )
            except requests.exceptions.Timeout:
                consecutive_get_timeouts += 1
                self._log("warn", f"Deneme {attempt}/{total_attempts}: Sunucu yoğun (zaman aşımı).")
            except requests.RequestException as exc:
                self._log("warn", f"Deneme {attempt}/{total_attempts}: Ağ hatası ({exc.__class__.__name__}).")

            if attempt < total_attempts:
                # Jittered backoff avoids synchronized collisions during peak hours
                base_wait = min(0.35 * (1.35 ** (attempt - 1)), 2.4)
                time.sleep(base_wait + random.uniform(0.05, 0.28))

        return LoginResult(
            status="unreachable",
            message=f"{total_attempts} denemede GSB portalından giriş onayı alınamadı.",
            attempts=total_attempts,
        )

    def complete_kick_and_login(
        self,
        pending: PendingKickContext,
        max_retries: int = 4,
        progress_cb: Callable[[str], None] | None = None,
    ) -> LoginResult:
        """Called after user confirms kicking the other device in 'ask' mode."""
        if progress_cb:
            progress_cb("Diğer cihazın oturumu sonlandırılıyor…")

        # If pending context is older than 90s, PrimeFaces ViewState may have expired -> re-run with auto policy
        if time.time() - pending.created_at > 90:
            self._log("info", "Onay penceresi süresi dolduğu için taze oturumla sonlandırma yapılıyor…")
            return self.login(
                pending.tc,
                pending.password,
                other_device_policy="auto",
                max_retries=max_retries,
                progress_cb=progress_cb,
            )

        ok, msg = self.execute_kick(pending)
        if not ok:
            # Fallback once with fresh session + auto kick
            return self.login(
                pending.tc,
                pending.password,
                other_device_policy="auto",
                max_retries=max_retries,
                progress_cb=progress_cb,
            )

        if progress_cb:
            progress_cb("Eski oturum sonlandırıldı, giriş tamamlanıyor…")
        time.sleep(1.4)
        res = self.login(
            pending.tc,
            pending.password,
            other_device_policy="auto",
            max_retries=max_retries,
            progress_cb=progress_cb,
        )
        if res.status in ("connected", "already_connected"):
            res.kicked_other_device = True
            res.message = "Diğer cihaz çıkarıldı ve GSB Wi-Fi bağlantısı kuruldu!"
        return res

    def end_session(self, timeout: float = 8.0) -> tuple[bool, str]:
        """Gracefully terminate the active GSB Wi-Fi session via PrimeFaces 'End Session'."""
        session = self._new_session()
        try:
            resp = self._request(session, "GET", INDEX_URL, allow_redirects=True, timeout=timeout)
            if page_has_login_form(resp.text):
                return True, "Aktif bir GSB oturumu zaten yok."
            params = find_end_session_params(resp.text)
            if not params:
                return False, "Oturum sonlandırma formu sayfada bulunamadı."
            action_url, form_name, source_id, view_state = params
            payload = {
                "javax.faces.partial.ajax": "true",
                "javax.faces.source": source_id,
                "javax.faces.partial.execute": "@all",
                "javax.faces.ViewState": view_state,
                form_name: form_name,
                source_id: source_id,
            }
            post_resp = self._request(
                session,
                "POST",
                action_url,
                data=payload,
                allow_redirects=False,
                timeout=timeout,
                headers={
                    "Content-Type": "application/x-www-form-urlencoded",
                    "Accept": "text/xml, application/xml, */*; q=0.01",
                    "Faces-Request": "partial/ajax",
                    "X-Requested-With": "XMLHttpRequest",
                    "Referer": INDEX_URL,
                    "Origin": BASE_URL,
                },
            )
            body_low = (post_resp.text or "").lower()
            if (300 <= post_resp.status_code < 400) or (
                post_resp.status_code == 200
                and "<partial-response" in body_low
                and "<error" not in body_low
            ):
                self._log("info", "GSB Wi-Fi oturumu güvenli şekilde sonlandırıldı.")
                return True, "Oturum başarıyla sonlandırıldı."
            return False, f"Oturum sonlandırma beklenmeyen yanıt döndürdü (HTTP {post_resp.status_code})."
        except requests.RequestException as exc:
            return False, f"Oturum sonlandırma hatası: {exc.__class__.__name__}"
