use adblock::{
    engine::Engine,
    lists::{FilterSet, ParseOptions},
    request::Request,
    resources::{PermissionMask, Resource},
};
use jni::{objects::{JClass, JString}, JNIEnv};
use once_cell::sync::Lazy;
use std::{
    collections::{HashSet, VecDeque},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        mpsc::{self, Sender, SyncSender},
        Mutex,
    },
    thread,
};

const EMBEDDED_EASYLIST: &str = include_str!("../../app/src/main/assets/easylist.txt");
const EMBEDDED_EASYPRIVACY: &str = include_str!("../../app/src/main/assets/easyprivacy.txt");
const EMBEDDED_UBLOCK: &str = include_str!("../../app/src/main/assets/ublock-filters.txt");
const EMBEDDED_BRAVE_UNBREAK: &str = include_str!("../../app/src/main/assets/brave-unbreak.txt");
const BRAVE_RESOURCES: &str = include_str!("../../app/src/main/assets/brave_resources.json");

fn build_engine(easylist: &str, easyprivacy: &str, ublock: &str, brave_unbreak: &str) -> Engine {
    let mut filters = FilterSet::new(false);
    filters.add_filter_list(easylist.to_owned(), ParseOptions::default());
    filters.add_filter_list(easyprivacy.to_owned(), ParseOptions::default());
    // Only official uBlock Origin rules receive the uBlock trusted-resource permission.
    filters.add_filter_list(
        ublock.to_owned(),
        ParseOptions { permissions: PermissionMask::from_bits(1), ..ParseOptions::default() },
    );
    // Only the official Brave-maintained compatibility list receives Brave resource permission.
    filters.add_filter_list(
        brave_unbreak.to_owned(),
        ParseOptions { permissions: PermissionMask::from_bits(2), ..ParseOptions::default() },
    );
    let mut engine = Engine::new_with_filter_set(filters);
    let resources: Vec<Resource> = serde_json::from_str(BRAVE_RESOURCES).unwrap_or_default();
    engine.use_resources(resources);
    engine
}

enum EngineCommand {
    Check(Request, SyncSender<bool>),
    CosmeticBundle(String, SyncSender<String>),
    Reload(String, String, String, String, SyncSender<bool>),
}

// Keep the engine on one worker thread to serialize filter lookups and avoid
// locking the rule engine on WebView callback threads.
static ENGINE: Lazy<Sender<EngineCommand>> = Lazy::new(|| {
    let (tx, rx) = mpsc::channel::<EngineCommand>();
    thread::Builder::new()
        .name("rust-adblock-engine".to_string())
        .spawn(move || {
            let mut engine = build_engine(EMBEDDED_EASYLIST, EMBEDDED_EASYPRIVACY, EMBEDDED_UBLOCK, EMBEDDED_BRAVE_UNBREAK);
            while let Ok(command) = rx.recv() {
                match command {
                    EngineCommand::Check(request, reply) => {
                        let blocked = engine.check_network_request(&request).should_block();
                        let _ = reply.send(blocked);
                    }
                    EngineCommand::CosmeticBundle(url, reply) => {
                        let resources = engine.url_cosmetic_resources(&url);
                        let mut selectors: Vec<String> = resources.hide_selectors.into_iter().collect();
                        selectors.sort_unstable();
                        let css = if selectors.is_empty() { String::new() }
                            else { format!("{}{{display:none!important;}}", selectors.join(",")) };
                        let mut action_strings: Vec<String> = resources.procedural_actions.into_iter().collect();
                        action_strings.sort_unstable();
                        let actions: Vec<serde_json::Value> = action_strings.into_iter()
                            .filter_map(|action| serde_json::from_str(&action).ok())
                            .collect();
                        let payload = serde_json::json!({
                            "css": css,
                            "scriptlets": resources.injected_script,
                            "procedural": actions,
                        }).to_string();
                        let _ = reply.send(payload);
                    }
                    EngineCommand::Reload(easylist, easyprivacy, ublock, brave_unbreak, reply) => {
                        // Drop the previous compiled engine first to avoid doubling its memory
                        // footprint while rebuilding on low-RAM TV boxes.
                        drop(engine);
                        engine = build_engine(&easylist, &easyprivacy, &ublock, &brave_unbreak);
                        let _ = reply.send(true);
                    }
                }
            }
        })
        .expect("failed to start adblock worker");
    tx
});
static BLOCKING_ENABLED: AtomicBool = AtomicBool::new(true);
static BLOCKED_COUNT: AtomicU64 = AtomicU64::new(0);
static SITE_EXCEPTIONS: Lazy<Mutex<HashSet<String>>> =
    Lazy::new(|| Mutex::new(HashSet::new()));
static HISTORY: Lazy<Mutex<VecDeque<String>>> =
    Lazy::new(|| Mutex::new(VecDeque::new()));

fn java_string(env: &mut JNIEnv, value: JString) -> String {
    env.get_string(&value).map(|s| s.into()).unwrap_or_default()
}

fn url_host(value: &str) -> Result<String, ()> {
    let start = value.find("://").ok_or(())? + 3;
    let authority = value[start..]
        .split(|c| c == '/' || c == '?' || c == '#')
        .next()
        .ok_or(())?;
    let host = authority
        .rsplit('@')
        .next()
        .unwrap_or(authority)
        .split(':')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    if host.is_empty() { Err(()) } else { Ok(host) }
}

fn site_is_enabled(url: &str) -> bool {
    let host = match url_host(url) {
        Ok(host) => host,
        Err(_) => return true,
    };
    SITE_EXCEPTIONS
        .lock()
        .map(|sites| !sites.contains(&host))
        .unwrap_or(true)
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeShouldBlock(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    source_url: JString,
    resource_type: JString,
    method: JString,
) -> jni::sys::jboolean {
    if !BLOCKING_ENABLED.load(Ordering::Relaxed) { return 0; }
    let url = java_string(&mut env, url);
    let source = java_string(&mut env, source_url);
    if !site_is_enabled(&source) { return 0; }
    if !(url.starts_with("http://") || url.starts_with("https://")) { return 0; }

    let kind = java_string(&mut env, resource_type);
    let method = java_string(&mut env, method).to_ascii_lowercase();
    let request = match Request::new(&url, &source, &kind, &method) {
        Ok(request) => request,
        Err(_) => return 0,
    };
    let (reply_tx, reply_rx) = mpsc::sync_channel(1);
    let blocked = ENGINE.send(EngineCommand::Check(request, reply_tx))
        .is_ok() && reply_rx.recv().unwrap_or(false);
    if blocked {
        BLOCKED_COUNT.fetch_add(1, Ordering::Relaxed);
        1
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeCosmeticBundle(
    mut env: JNIEnv,
    _class: JClass,
    page_url: JString,
) -> jni::sys::jstring {
    let url = java_string(&mut env, page_url);
    let bundle = if BLOCKING_ENABLED.load(Ordering::Relaxed) && site_is_enabled(&url) {
        let (reply_tx, reply_rx) = mpsc::sync_channel(1);
        if ENGINE.send(EngineCommand::CosmeticBundle(url, reply_tx)).is_ok() {
            reply_rx.recv().unwrap_or_else(|_| "{\"css\":\"\",\"scriptlets\":\"\",\"procedural\":[]}".to_string())
        } else { "{\"css\":\"\",\"scriptlets\":\"\",\"procedural\":[]}".to_string() }
    } else { "{\"css\":\"\",\"scriptlets\":\"\",\"procedural\":[]}".to_string() };
    env.new_string(bundle).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeReloadFilters(
    mut env: JNIEnv,
    _class: JClass,
    easylist: JString,
    easyprivacy: JString,
    ublock: JString,
    brave_unbreak: JString,
) -> jni::sys::jboolean {
    let easylist = java_string(&mut env, easylist);
    let easyprivacy = java_string(&mut env, easyprivacy);
    let ublock = java_string(&mut env, ublock);
    let brave_unbreak = java_string(&mut env, brave_unbreak);
    if easylist.trim().is_empty() || easyprivacy.trim().is_empty() { return 0; }
    let (reply_tx, reply_rx) = mpsc::sync_channel(1);
    if ENGINE.send(EngineCommand::Reload(easylist, easyprivacy, ublock, brave_unbreak, reply_tx)).is_ok()
        && reply_rx.recv().unwrap_or(false) { 1 } else { 0 }
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeSetBlocking(
    _env: JNIEnv, _class: JClass, enabled: jni::sys::jboolean,
) {
    BLOCKING_ENABLED.store(enabled != 0, Ordering::Relaxed);
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeIsBlockingEnabled(
    _env: JNIEnv, _class: JClass,
) -> jni::sys::jboolean {
    if BLOCKING_ENABLED.load(Ordering::Relaxed) { 1 } else { 0 }
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeBlockedCount(
    _env: JNIEnv, _class: JClass,
) -> jni::sys::jlong {
    BLOCKED_COUNT.load(Ordering::Relaxed) as jni::sys::jlong
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeResetBlockedCount(
    _env: JNIEnv, _class: JClass,
) {
    BLOCKED_COUNT.store(0, Ordering::Relaxed);
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeSetSiteBlocking(
    mut env: JNIEnv, _class: JClass, host: JString, enabled: jni::sys::jboolean,
) {
    let host = java_string(&mut env, host).to_ascii_lowercase();
    if host.is_empty() { return; }
    if let Ok(mut sites) = SITE_EXCEPTIONS.lock() {
        if enabled != 0 { sites.remove(&host); } else { sites.insert(host); }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeIsSiteBlockingEnabled(
    mut env: JNIEnv, _class: JClass, host: JString,
) -> jni::sys::jboolean {
    let host = java_string(&mut env, host).to_ascii_lowercase();
    let enabled = SITE_EXCEPTIONS.lock()
        .map(|sites| !sites.contains(&host))
        .unwrap_or(true);
    if enabled { 1 } else { 0 }
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeHistoryAdd(
    mut env: JNIEnv, _class: JClass, url: JString,
) {
    let url = java_string(&mut env, url);
    if url.is_empty() { return; }
    if let Ok(mut history) = HISTORY.lock() {
        if history.back().map(|last| last == &url).unwrap_or(false) { return; }
        history.push_back(url);
        while history.len() > 200 { history.pop_front(); }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeHistoryClear(
    _env: JNIEnv, _class: JClass,
) {
    if let Ok(mut history) = HISTORY.lock() { history.clear(); }
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeHistoryCount(
    _env: JNIEnv, _class: JClass,
) -> jni::sys::jint {
    HISTORY.lock().map(|history| history.len() as i32).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_tvbrowser_rusttv_BrowserNative_nativeHistoryAt(
    mut env: JNIEnv, _class: JClass, index: jni::sys::jint,
) -> jni::sys::jstring {
    let value = HISTORY.lock().ok().and_then(|history| {
        let len = history.len();
        history.get(len.checked_sub(index as usize + 1)?).cloned()
    }).unwrap_or_default();
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
