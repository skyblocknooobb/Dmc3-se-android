use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::Path;
use zip::write::SimpleFileOptions;
use zip::CompressionMethod;

#[derive(Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProbeReport {
    schema: u32,
    app_version: String,
    timestamp_utc: String,
    device: Value,
    drivers: Vec<Value>,
    selected_tier: String,
}

fn driver_passed(d: &Value) -> bool {
    if d.get("crashed").and_then(Value::as_bool).unwrap_or(false) {
        return false;
    }
    if !d.get("loaded").and_then(Value::as_bool).unwrap_or(false) {
        return false;
    }
    let tests = match d.get("tests") {
        Some(t) => t,
        None => return false,
    };
    let tri = tests.get("triangle").and_then(Value::as_bool).unwrap_or(false);
    let depth = tests.get("depth").and_then(Value::as_bool).unwrap_or(false);
    let readback = tests.get("readback").and_then(Value::as_bool).unwrap_or(false);
    let ratio = d.get("nonBlackRatio").and_then(Value::as_f64).unwrap_or(0.0);
    // A and B run DXVK 2.6.2: need BC and no known gap. A may lack swapchain (M2 risk).
    let tier = d.get("tier").and_then(Value::as_str).unwrap_or("");
    let bc = tests.get("bcQuad").and_then(Value::as_bool).unwrap_or(false);
    let gap = d.get("missingDxvk262").and_then(Value::as_array).is_some_and(|m| {
        m.iter().any(|x| tier != "A" || x.as_str() != Some("VK_KHR_swapchain"))
    });
    tri && depth && readback && ratio > 0.0 && (tier == "C" || (bc && !gap))
}

fn select_tier(drivers: &[Value]) -> String {
    for preferred in ["A", "B", "C"] {
        if drivers.iter().any(|d| {
            d.get("tier").and_then(Value::as_str) == Some(preferred) && driver_passed(d)
        }) {
            return preferred.to_string();
        }
    }
    "none".to_string()
}

fn write_atomic(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("json.tmp");
    {
        let mut f = File::create(&tmp)?;
        f.write_all(bytes)?;
        f.flush()?;
        f.sync_all()?;
    }
    fs::rename(&tmp, path)
}

#[no_mangle]
pub extern "system" fn Java_com_dmc3recomp_probe_NativeDiag_mergeProbeReport(
    mut env: JNIEnv,
    _class: JClass,
    device_json: JString,
    driver_entries_json: JString,
    app_version: JString,
    timestamp_utc: JString,
    output_path: JString,
) -> jstring {
    let device_str: String = env.get_string(&device_json).map(Into::into).unwrap_or_default();
    let drivers_str: String = env
        .get_string(&driver_entries_json)
        .map(Into::into)
        .unwrap_or_default();
    let version_str: String = env.get_string(&app_version).map(Into::into).unwrap_or_default();
    let ts_str: String = env.get_string(&timestamp_utc).map(Into::into).unwrap_or_default();
    let out_str: String = env.get_string(&output_path).map(Into::into).unwrap_or_default();

    let device: Value = serde_json::from_str(&device_str).unwrap_or(Value::Object(Default::default()));
    let drivers: Vec<Value> = serde_json::from_str(&drivers_str).unwrap_or_default();
    let selected_tier = select_tier(&drivers);

    let report = ProbeReport {
        schema: 1,
        app_version: version_str,
        timestamp_utc: ts_str,
        device,
        drivers,
        selected_tier,
    };

    let json = serde_json::to_string_pretty(&report)
        .unwrap_or_else(|e| format!("{{\"error\":\"serialize: {e}\"}}"));
    let _ = write_atomic(Path::new(&out_str), json.as_bytes());

    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_dmc3recomp_probe_NativeDiag_sha256File(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let path_str: String = env.get_string(&path).map(Into::into).unwrap_or_default();
    let hex = compute_sha256(Path::new(&path_str)).unwrap_or_default();
    env.new_string(hex)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn compute_sha256(path: &Path) -> std::io::Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let digest = hasher.finalize();
    let mut out = String::with_capacity(64);
    for b in digest {
        out.push_str(&format!("{:02x}", b));
    }
    Ok(out)
}

#[no_mangle]
pub extern "system" fn Java_com_dmc3recomp_probe_NativeDiag_exportDiagnosticZip(
    mut env: JNIEnv,
    _class: JClass,
    probe_json_path: JString,
    logcat_text: JString,
    zip_path: JString,
) -> jboolean {
    let probe_path: String = env.get_string(&probe_json_path).map(Into::into).unwrap_or_default();
    let logcat: String = env.get_string(&logcat_text).map(Into::into).unwrap_or_default();
    let zip_out: String = env.get_string(&zip_path).map(Into::into).unwrap_or_default();

    let res = (|| -> std::io::Result<()> {
        let probe_bytes = fs::read(&probe_path)?;
        let out_path = Path::new(&zip_out);
        if let Some(parent) = out_path.parent() {
            fs::create_dir_all(parent)?;
        }
        let file = File::create(out_path)?;
        let mut zip = zip::ZipWriter::new(file);
        let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);

        zip.start_file("probe.json", opts)?;
        zip.write_all(&probe_bytes)?;

        if !logcat.is_empty() {
            zip.start_file("logcat.txt", opts)?;
            zip.write_all(logcat.as_bytes())?;
        }
        zip.finish()?;
        Ok(())
    })();

    if res.is_ok() { JNI_TRUE } else { JNI_FALSE }
}


#[no_mangle]
pub extern "system" fn Java_com_dmc3recomp_probe_NativeDiag_exportM2Zip(
    mut env: JNIEnv, _class: JClass,
    m2_json_path: JString, stage_path: JString, logcat_text: JString, zip_path: JString,
) -> jboolean {
    let m2p: String = env.get_string(&m2_json_path).map(Into::into).unwrap_or_default();
    let stp: String = env.get_string(&stage_path).map(Into::into).unwrap_or_default();
    let lc: String = env.get_string(&logcat_text).map(Into::into).unwrap_or_default();
    let zp: String = env.get_string(&zip_path).map(Into::into).unwrap_or_default();
    let res = (|| -> std::io::Result<()> {
        let out = Path::new(&zp);
        if let Some(p) = out.parent() { fs::create_dir_all(p)?; }
        let mut zip = zip::ZipWriter::new(File::create(out)?);
        let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
        if let Ok(b) = fs::read(&m2p) { zip.start_file("m2.json", opts)?; zip.write_all(&b)?; }
        if let Ok(b) = fs::read(&stp) { zip.start_file("stage.txt", opts)?; zip.write_all(&b)?; }
        if !lc.is_empty() { zip.start_file("logcat.txt", opts)?; zip.write_all(lc.as_bytes())?; }
        zip.finish()?; Ok(())
    })();
    if res.is_ok() { JNI_TRUE } else { JNI_FALSE }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn prefers_tier_a_when_passing() {
        let drivers = vec![
            json!({"tier":"A","loaded":true,"crashed":false,"nonBlackRatio":0.42,
                   "tests":{"triangle":true,"bcQuad":true,"depth":true,"readback":true}}),
            json!({"tier":"B","loaded":true,"crashed":false,"nonBlackRatio":0.42,
                   "tests":{"triangle":true,"bcQuad":true,"depth":true,"readback":true}}),
        ];
        assert_eq!(select_tier(&drivers), "A");
    }

    #[test]
    fn falls_back_to_b_when_a_crashes() {
        let drivers = vec![
            json!({"tier":"A","loaded":false,"crashed":true,"crashCount":2}),
            json!({"tier":"B","loaded":true,"crashed":false,"nonBlackRatio":0.25,
                   "tests":{"triangle":true,"bcQuad":true,"depth":true,"readback":true}}),
        ];
        assert_eq!(select_tier(&drivers), "B");
    }

    #[test]
    fn returns_none_on_black_readback() {
        let drivers = vec![
            json!({"tier":"A","loaded":true,"crashed":false,"nonBlackRatio":0.0,
                   "tests":{"triangle":true,"bcQuad":true,"depth":true,"readback":true}}),
        ];
        assert_eq!(select_tier(&drivers), "none");
    }
}
