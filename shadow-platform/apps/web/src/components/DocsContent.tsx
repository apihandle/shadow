"use client";
import { useState } from "react";

type Lang = "en" | "hi";
const SECTIONS = [
  ["setup", "2-Minute Setup", "2-Minute Setup"],
  ["restricted", "Restricted Settings Unlock", "Restricted Settings Unlock"],
  ["airplane", "Airplane-Mode Verification", "Airplane-Mode Verification"],
  ["safety", "SafetyGate Rules", "SafetyGate Rules"],
  ["keys", "Ed25519 Key Verification", "Ed25519 Key Verification"],
  ["build", "Building from Source", "Source se Build"],
] as const;

export default function DocsContent() {
  const [lang, setLang] = useState<Lang>("en");
  const hi = lang === "hi";
  return (
    <div className="docs">
      <aside>
        <div className="seg" role="group" aria-label="Language" style={{ marginBottom: 18 }}>
          <button className={lang === "en" ? "active" : ""} onClick={() => setLang("en")}>EN</button>
          <button className={lang === "hi" ? "active" : ""} onClick={() => setLang("hi")}>HI / Hinglish</button>
        </div>
        {SECTIONS.map(([id, en, hiLabel]) => (
          <a key={id} href={`#${id}`}>{hi ? hiLabel : en}</a>
        ))}
      </aside>
      <article>
        <h2 id="setup">{hi ? "2-Minute Setup" : "2-Minute Setup"}</h2>
        {hi ? (
          <>
            <p>Shadow poora offline chalta hai — account, cloud ya root ki zaroorat nahi. Bas ye steps follow karo:</p>
            <ol>
              <li><a href="/download">Download page</a> se latest APK lo aur SHA-256 verify karo.</li>
              <li>APK install karo. Pehli baar Android “unknown apps” ki permission mangega — sirf Shadow ke liye allow karo.</li>
              <li>App kholo. Onboarding tumhare phone ki RAM dekh kar sahi profile (Eco / Balanced / Performance) chunta hai.</li>
              <li>Recommended GGUF model aur Vosk voice pack download karo. 8x parallel download hota hai, beech me ruke to resume ho jata hai.</li>
              <li>Microphone aur notification permission do, phir Accessibility service on karo (neeche wala section dekho).</li>
              <li>“Hey Shadow” bolo ya dashboard se command type karo — jaise <code>YouTube kholo aur search karo</code>.</li>
            </ol>
          </>
        ) : (
          <>
            <p>Shadow runs fully offline — no account, no cloud, no root. Five steps:</p>
            <ol>
              <li>Download the latest APK from the <a href="/download">download page</a> and verify its SHA-256.</li>
              <li>Install it. Android will ask to allow installs from your browser — allow it for Shadow only.</li>
              <li>Open the app. Onboarding reads your RAM and picks the right profile (Eco / Balanced / Performance).</li>
              <li>Download the recommended GGUF model and Vosk voice pack. Downloads run 8x parallel and resume after interruptions.</li>
              <li>Grant microphone and notification permission, then enable the Accessibility service (next section).</li>
              <li>Say “Hey Shadow” or type a command — for example <code>Open YouTube and search</code>.</li>
            </ol>
          </>
        )}

        <h2 id="restricted">{hi ? "Android 13+ Restricted Settings Unlock" : "Android 13+ Restricted Settings Unlock"}</h2>
        {hi ? (
          <>
            <p>
              Android 13 ke baad, browser se install hue apps ke liye Accessibility
              setting greyed-out dikhti hai. Ye Android ki safety hai, Shadow ki galti nahi.
              Unlock karne ke liye:
            </p>
            <ol>
              <li>Phone ki <strong>Settings → Apps → Shadow</strong> kholo.</li>
              <li>Upar right corner me <strong>⋮ (3-dot menu)</strong> tap karo.</li>
              <li><strong>Allow restricted settings</strong> chuno aur PIN/fingerprint se confirm karo.</li>
              <li>Ab <strong>Settings → Accessibility → Installed apps → Shadow</strong> me jaakar service ON karo.</li>
            </ol>
            <p>Shadow khud kabhi apni protection band nahi karta, aur double Volume-Down dabane se agent turant ruk jata hai (kill switch).</p>
          </>
        ) : (
          <>
            <p>
              Since Android 13, the Accessibility toggle is greyed out for apps
              installed outside the Play Store. That is an Android safeguard, not
              a Shadow error. To unlock it:
            </p>
            <ol>
              <li>Open <strong>Settings → Apps → Shadow</strong>.</li>
              <li>Tap the <strong>⋮ menu</strong> in the top-right corner.</li>
              <li>Choose <strong>Allow restricted settings</strong> and confirm with PIN/fingerprint.</li>
              <li>Then enable the service under <strong>Settings → Accessibility → Installed apps → Shadow</strong>.</li>
            </ol>
            <p>Shadow never disables its own protection, and double-pressing Volume Down stops the agent instantly (kill switch).</p>
          </>
        )}

        <h2 id="airplane">{hi ? "Airplane-Mode Verification" : "Airplane-Mode Verification"}</h2>
        {hi ? (
          <p>
            Model download ke baad Airplane Mode ON karo aur command do. Voice
            recognition (Vosk), sochna (llama.cpp) aur action (Accessibility) —
            teeno phone ke andar hote hain, isliye sab bina internet ke chalna chahiye.
            Settings me <strong>Airplane-Mode Self-Check</strong> real state dikhata hai:
            airplane mode, internet, model ready hai ya nahi, accessibility aur listening state.
          </p>
        ) : (
          <p>
            After downloading a model, turn on Airplane Mode and give a command.
            Voice recognition (Vosk), reasoning (llama.cpp) and actions
            (Accessibility) all happen on the phone, so everything must keep
            working with no network. The in-app <strong>Airplane-Mode Self-Check</strong>{" "}
            reports the real state: airplane mode, internet presence, model
            readiness, accessibility and listening state.
          </p>
        )}

        <h2 id="safety">SafetyGate Rules</h2>
        {hi ? (
          <>
            <p>Har action screen ko chhoone se pehle SafetyGate se guzarta hai:</p>
            <ul>
              <li><strong>Blocked:</strong> password fields, OTP/PIN type karna, factory reset, device admin, Shadow ki apni protection band karna.</li>
              <li><strong>Confirm required:</strong> payment/UPI, delete/uninstall/clear data, message bhejna, permission grant karna, payment apps kholna.</li>
              <li><strong>Safe:</strong> normal navigation — tap, scroll, app kholna, back/home.</li>
            </ul>
            <p>Password aur OTP fields model ko kabhi dikhte hi nahi — screen snapshot me wo <code>[REDACTED_PASSWORD]</code> / <code>[REDACTED_CODE]</code> ban jate hain.</p>
          </>
        ) : (
          <>
            <p>Every action passes the SafetyGate before anything touches the screen:</p>
            <ul>
              <li><strong>Blocked:</strong> password fields, typing OTP/PIN, factory reset, device admin, disabling Shadow&apos;s own protection.</li>
              <li><strong>Confirm required:</strong> payments/UPI, delete/uninstall/clear data, sending messages, granting permissions, opening payment apps.</li>
              <li><strong>Safe:</strong> ordinary navigation — tap, scroll, open app, back/home.</li>
            </ul>
            <p>Password and OTP values never reach the model — they are redacted as <code>[REDACTED_PASSWORD]</code> / <code>[REDACTED_CODE]</code> in the screen snapshot.</p>
          </>
        )}

        <h2 id="keys">{hi ? "Ed25519 Key Verification" : "Ed25519 Key Verification"}</h2>
        {hi ? (
          <>
            <p>
              Catalog, release aur safety-rule payloads Ed25519 se signed hote hain.
              Headers: <code>X-Shadow-Signature</code>, <code>X-Shadow-Key-Id</code>,{" "}
              <code>X-Shadow-Timestamp</code>. Signed bytes hain <code>&lt;timestamp&gt;.&lt;body&gt;</code>.
              Public keys yahan milti hain:
            </p>
            <pre>{`GET https://shadowx-api-bice.vercel.app/api/v1/public/keys`}</pre>
            <p>
              Key rotation ke time purani key <code>ROTATING</code> state me rehti hai,
              taaki purane installs break na hon. Revoked keys kabhi serve nahi hoti.
            </p>
          </>
        ) : (
          <>
            <p>
              Catalog, release and safety-rule payloads are Ed25519-signed with
              headers <code>X-Shadow-Signature</code>, <code>X-Shadow-Key-Id</code> and{" "}
              <code>X-Shadow-Timestamp</code>. The signed bytes are{" "}
              <code>&lt;timestamp&gt;.&lt;body&gt;</code>. Public keys:
            </p>
            <pre>{`GET https://shadowx-api-bice.vercel.app/api/v1/public/keys`}</pre>
            <p>
              During rotation the previous key stays published as <code>ROTATING</code>{" "}
              so existing installs never break. Revoked keys are never served.
            </p>
          </>
        )}

        <h2 id="build">{hi ? "Source se Build" : "Building from Source"}</h2>
        <pre>{`git clone https://github.com/apihandle/shadow.git
cd shadow
git clone https://github.com/ggml-org/llama.cpp.git app/src/main/cpp/llama.cpp
git -C app/src/main/cpp/llama.cpp checkout 5090ef2882aa8c665218b633b840ef48afd186c0
./gradlew testDebugUnitTest
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk`}</pre>
        <p>
          {hi
            ? "Android Studio, JDK 17, NDK r26 aur CMake 3.22 chahiye. Platform (API + web) shadow-platform/ me hai: pnpm install, phir pnpm build."
            : "Requires Android Studio, JDK 17, NDK r26 and CMake 3.22. The platform (API + web) lives in shadow-platform/: pnpm install, then pnpm build."}
        </p>
      </article>
    </div>
  );
}
