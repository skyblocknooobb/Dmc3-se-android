import os

# 1. CMakeLists.txt
cp = "runtime/gfx/CMakeLists.txt"
csrc = open(cp).read()
if "dmc3_m4" not in csrc:
    csrc += """
add_library(dmc3_m4 SHARED gfx_m4.cpp)
target_link_libraries(dmc3_m4 android log dl)
"""
    open(cp, "w").write(csrc)
    print("Patched CMakeLists.txt")

# 2. AndroidManifest.xml
mp = "app/src/main/AndroidManifest.xml"
msrc = open(mp).read()
if "M4Activity" not in msrc:
    anchor = "</application>"
    assert anchor in msrc, "No </application> in AndroidManifest.xml"
    act = """        <activity
            android:name="com.dmc3recomp.gfx.M4Activity"
            android:exported="false"
            android:process=":gfx"
            android:screenOrientation="sensorLandscape"
            android:theme="@style/Theme.AppCompat.NoActionBar" />
"""
    msrc = msrc.replace(anchor, act + anchor, 1)
    open(mp, "w").write(msrc)
    print("Patched AndroidManifest.xml")

# 3. MainActivity.kt
kp = "app/src/main/java/com/dmc3recomp/probe/MainActivity.kt"
ksrc = open(kp).read()
if "M4Activity" not in ksrc:
    imp = "import com.dmc3recomp.gfx.M2bActivity"
    if imp in ksrc:
        ksrc = ksrc.replace(imp, imp + "\nimport com.dmc3recomp.gfx.M4Activity", 1)
    anchor = "m2bBtn"
    assert anchor in ksrc, "No m2bBtn anchor in MainActivity.kt"
    btn = """
        val m4Btn = Button(this).apply {
            text = "Launch DMC3SE (M4)"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, M4Activity::class.java))
            }
        }
        root.addView(m4Btn)
"""
    idx = ksrc.find("setContentView(root)")
    assert idx != -1, "No setContentView(root) in MainActivity.kt"
    ksrc = ksrc[:idx] + btn + "        " + ksrc[idx:]
    open(kp, "w").write(ksrc)
    print("Patched MainActivity.kt")
