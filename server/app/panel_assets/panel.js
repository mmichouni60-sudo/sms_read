"use strict";
const $ = id => document.getElementById(id);
let session = null, banks = [], draft = [], revision = 0, configured = false, dirty = false, editing = null, busy = false;
const number = value => new Intl.NumberFormat("fa-IR").format(value);
const showNotice = (message, type = "") => { $("notice").textContent = message; $("notice").className = "notice " + type; };
function setBusy(value) {
  busy = value;
  for (const id of ["save","reload","new-template","logout","cancel"]) $(id).disabled = value;
  for (const control of document.querySelectorAll("#login-form button, #bank-form button, #bank-form input, #template-form input, #template-form select, #template-form textarea, #template-form button")) control.disabled = value;
}
async function api(path, method = "GET", body) {
  const headers = {"X-SMS-Panel": "1"};
  if (body !== undefined) headers["Content-Type"] = "application/json";
  if (session && method !== "GET") headers["X-CSRF-Token"] = session.csrf_token;
  const response = await fetch("/panel/api/" + path, {
    method, headers, credentials: "same-origin", cache: "no-store",
    body: body === undefined ? undefined : JSON.stringify(body)
  });
  if (!response.ok) {
    const error = new Error("Panel request failed");
    error.status = response.status;
    throw error;
  }
  return response.json();
}
function errorNotice(error) {
  if (error.status === 401) {
    hideDashboard();
    showNotice("ورود ناموفق یا نشست منقضی شده است. دوباره وارد شوید.", "error");
  } else if (error.status === 409) {
    showNotice("نسخه دیگری از تنظیمات ذخیره شده است. پیش از ادامه، بازخوانی کنید.", "error");
  } else if (error.status === 422) {
    showNotice("قالب یا مقادیر معتبر نیست. فرستنده، واحد، تاریخ، جهت، مبلغ و مانده را بررسی کنید.", "error");
  } else if (error.status === 403) {
    showNotice("درخواست مجاز نیست. از آدرس اصلی HTTPS پنل وارد شوید.", "error");
  } else showNotice("ارتباط یا سرویس در دسترس نیست. دوباره تلاش کنید.", "error");
}
function hideDashboard() {
  session = null; banks = []; draft = []; dirty = false; editing = null; revision = 0; configured = false;
  $("login").hidden = false; $("dashboard").hidden = true; $("account").hidden = true; $("editor").hidden = true;
  $("username").textContent = ""; $("templates").replaceChildren(); $("pattern").value = ""; $("sender").value = ""; $("bank-name").value = ""; clearPreview();
}
function bankName(code) { return banks.find(b => b.bank_code === code)?.display_name_fa || code; }
function render() {
  const active = draft.filter(t => t.enabled);
  $("bank-count").textContent = number(new Set(active.map(t => t.bank_code)).size);
  $("active-count").textContent = number(active.length);
  $("revision").textContent = number(revision);
  $("draft-state").textContent = dirty ? "تغییرات ذخیره نشده" : configured ? "ذخیره‌شده" : "هنوز تنظیم نشده";
  $("empty").hidden = draft.length > 0; $("template-table").hidden = !draft.length;
  $("templates").replaceChildren();
  draft.forEach((t, index) => {
    const tr = document.createElement("tr");
    for (const [value, style] of [[bankName(t.bank_code), ""], [t.sender, "sender"], [t.direction === "DEPOSIT" ? "واریز" : "برداشت", ""], [t.unit === "RIAL" ? "ریال" : "تومان", ""], [t.enabled ? "فعال" : "غیرفعال", t.enabled ? "status" : "disabled-status"]]) {
      const td = document.createElement("td"); td.textContent = value; td.className = style; tr.append(td);
    }
    const actions = document.createElement("td");
    for (const [label, action] of [["ویرایش", () => openEditor(index)], ["حذف", () => {
      if (busy || !confirm("این قالب از پیش‌نویس حذف شود؟")) return;
      draft.splice(index, 1); dirty = true; closeEditor(); render();
    }]]) {
      const button = document.createElement("button"); button.type = "button"; button.className = "quiet";
      button.textContent = label; button.addEventListener("click", action); actions.append(button);
    }
    tr.append(actions); $("templates").append(tr);
  });
}
function applySnapshot(profile) {
  revision = profile.revision; configured = profile.configured; draft = profile.templates.slice(); dirty = false;
  closeEditor(); render();
}
function applyCatalog(catalog) {
  const selected = $("bank").value;
  banks = catalog.banks;
  $("bank").replaceChildren();
  banks.forEach(b => { const option = document.createElement("option"); option.value = b.bank_code; option.textContent = b.display_name_fa + (b.is_private ? " (اختصاصی)" : ""); $("bank").append(option); });
  if (banks.some(b => b.bank_code === selected)) $("bank").value = selected;
}
function clearPreview() {
  $("preview-sender").value = ""; $("preview-text").value = "";
  $("preview-result").textContent = ""; $("preview-result").hidden = true;
}
async function showDashboard() {
  const [catalog, profile] = await Promise.all([api("catalog"), api("profile")]);
  applyCatalog(catalog);
  $("username").textContent = session.username;
  $("account").hidden = false; $("login").hidden = true; $("dashboard").hidden = false;
  applySnapshot(profile); showNotice("");
}
function openEditor(index = null) {
  if (busy || (index === null && draft.length >= 50)) {
    if (!busy) showNotice("حداکثر ۵۰ قالب مجاز است.", "error");
    return;
  }
  if (!$("editor").hidden && !confirm("تغییرات ذخیره‌نشده فرم کنار گذاشته شود؟")) return;
  editing = index; const t = index === null ? null : draft[index];
  $("editor-title").textContent = t ? "ویرایش قالب" : "قالب جدید";
  $("bank").value = t?.bank_code || banks[0]?.bank_code || "";
  $("sender").value = t?.sender || "";
  $("direction").value = t?.direction || "WITHDRAWAL";
  $("unit").value = t?.unit || "RIAL"; $("pattern").value = t?.pattern || "";
  $("date-layout").value = t?.date_layout || ""; $("enabled").checked = t?.enabled ?? true;
  clearPreview(); $("editor").hidden = false; $("sender").focus();
}
function closeEditor() { editing = null; $("editor").hidden = true; $("pattern").value = ""; $("sender").value = ""; clearPreview(); }
$("login-form").addEventListener("submit", async event => {
  event.preventDefault(); if (busy) return;
  setBusy(true);
  const body = {username: $("login-name").value, password: $("login-password").value};
  $("login-password").value = "";
  try { session = await api("login", "POST", body); body.password = ""; await showDashboard(); }
  catch (error) { body.password = ""; errorNotice(error); }
  finally { setBusy(false); }
});
$("new-template").addEventListener("click", () => openEditor());
$("cancel").addEventListener("click", () => { if (!busy) closeEditor(); });
$("example").addEventListener("click", () => {
  if ($("pattern").value && !confirm("الگوی فعلی با نمونه آموزشی جایگزین شود؟")) return;
  $("pattern").value = "حساب{account}\nبرداشت{amount}\nمانده{balance}\n{date}";
  $("direction").value = "WITHDRAWAL"; $("date-layout").value = "JALALI_MONTH_DAY_DASH"; clearPreview();
});
function editorTemplate() {
  return {template_id: editing === null ? crypto.randomUUID() : draft[editing].template_id,
    bank_code: $("bank").value, sender: $("sender").value.trim(), direction: $("direction").value,
    unit: $("unit").value, pattern: $("pattern").value.trim(), date_layout: $("date-layout").value || null, enabled: $("enabled").checked};
}
$("template-form").addEventListener("submit", event => {
  event.preventDefault(); if (busy) return;
  const t = editorTemplate();
  if (!t.bank_code || !t.sender || !t.pattern.includes("{amount}") || !t.pattern.includes("{balance}")) {
    showNotice("بانک، فرستنده دقیق و جای‌نگهدار مبلغ و مانده لازم‌اند.", "error"); return;
  }
  if (editing === null) draft.push(t); else draft[editing] = t;
  dirty = true; closeEditor(); render(); showNotice("پیش‌نویس به‌روزرسانی شد؛ برای ثبت نهایی، تنظیمات را در سرور ذخیره کنید.");
});
$("bank-form").addEventListener("submit", async event => {
  event.preventDefault(); if (busy) return;
  setBusy(true);
  try {
    const bank = await api("banks", "POST", {display_name_fa: $("bank-name").value.trim()});
    applyCatalog({banks: [...banks, bank]});
    if (!$("editor").hidden && editing === null) { $("bank").value = bank.bank_code; $("preview-result").hidden = true; $("preview-result").textContent = ""; }
    $("bank-name").value = "";
    showNotice("بانک اختصاصی ثبت شد؛ اکنون می‌توانید برای آن قالب بسازید.", "ok");
  } catch (error) {
    if (error.status === 409) showNotice("بانکی با این نام در فهرست شما وجود دارد.", "error");
    else errorNotice(error);
  } finally { setBusy(false); }
});
$("template-form").addEventListener("input", () => { $("preview-result").hidden = true; $("preview-result").textContent = ""; });
$("preview").addEventListener("click", async () => {
  if (busy) return;
  const t = editorTemplate(), sample_sender = $("preview-sender").value, sample_text = $("preview-text").value;
  if (!sample_sender.trim() || !sample_text.trim() || !t.sender || !t.pattern || !t.bank_code) {
    showNotice("قالب، فرستنده و متن نمونه ساختگی را کامل کنید.", "error"); return;
  }
  setBusy(true);
  try {
    const result = await api("preview", "POST", {template:t, sample_sender, sample_text});
    const p = $("preview-result"); p.hidden = false;
    const reasons = {SENDER_MISMATCH:"فرستنده مطابق قالب نیست.", TEXT_MISMATCH:"متن کامل با قالب تطبیق ندارد.",
      INVALID_AMOUNT:"مبلغ یا مانده نامعتبر است.", INVALID_DATE:"اجزای تاریخ یا ساعت نامعتبر است.",
      INVALID_ACCOUNT:"نشانه حساب نامعتبر است.", AUTHENTICATION_MESSAGE:"پیام احراز هویت پذیرفته نمی‌شود.", AMBIGUOUS_TEMPLATE:"مرز فیلدهای قالب مبهم است.", UNSAFE_MESSAGE:"پیام ناموفق یا غیرقابل اعتماد پذیرفته نمی‌شود."};
    p.className = "notice " + (result.matched ? "ok" : "error");
    if (result.matched) {
      p.textContent = ["تطبیق اولیه موفق (بدون ذخیره)", result.direction === "DEPOSIT" ? "واریز" : "برداشت",
        "مبلغ: " + number(BigInt(result.amount_irr)) + " ریال", "مانده: " + number(BigInt(result.balance_irr)) + " ریال",
        "نشانه حساب: " + (result.account_hint || "ندارد"), "تاریخ گزارش‌شده: " + (result.reported_date || "ندارد")].join("\n");
    } else p.textContent = reasons[result.reason] || "تطبیق ناموفق";
    showNotice("");
  } catch (error) { errorNotice(error); }
  finally { setBusy(false); }
});
$("save").addEventListener("click", async () => {
  if (busy) return;
  if (!$("editor").hidden) { showNotice("ابتدا فرم قالب را اعمال یا لغو کنید.", "error"); return; }
  if (!draft.some(t => t.enabled) && !confirm("پروفایل بدون قالب فعال ذخیره شود؟ بعد از اتصال موبایل، پردازش قالب‌ها متوقف خواهد شد.")) return;
  setBusy(true);
  try { applySnapshot(await api("profile", "PUT", {schema_version:1, expected_revision:revision, templates:draft})); showNotice("تنظیمات در سرور ذخیره شد.", "ok"); }
  catch (error) { errorNotice(error); }
  finally { setBusy(false); }
});
$("reload").addEventListener("click", async () => {
  if (busy || ((dirty || !$("editor").hidden) && !confirm("تغییرات محلی کنار گذاشته و نسخه سرور بازخوانی شود؟"))) return;
  setBusy(true);
  try { const [catalog, profile] = await Promise.all([api("catalog"), api("profile")]); applyCatalog(catalog); applySnapshot(profile); showNotice("تنظیمات سرور بازخوانی شد.", "ok"); }
  catch (error) { errorNotice(error); }
  finally { setBusy(false); }
});
$("logout").addEventListener("click", async () => {
  if (busy || ((dirty || !$("editor").hidden) && !confirm("تغییرات ذخیره‌نشده کنار گذاشته شود؟"))) return;
  setBusy(true);
  try { await api("logout", "POST"); hideDashboard(); showNotice("از حساب خارج شدید.", "ok"); }
  catch (error) { errorNotice(error); }
  finally { setBusy(false); }
});
(async () => {
  setBusy(true);
  try { session = await api("session"); await showDashboard(); }
  catch (error) { hideDashboard(); if(error.status === 401) showNotice(""); else errorNotice(error); }
  finally { setBusy(false); }
})();
