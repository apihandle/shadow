import DownloadHub, { type ReleaseByChannel } from "@/components/DownloadHub";
import { fetchLatestRelease } from "@/lib/api";

export const revalidate = 60;
export const metadata = { title: "Download Shadow — Verified APK" };

export default async function DownloadPage() {
  const [stable, beta, nightly] = await Promise.all([
    fetchLatestRelease("STABLE"), fetchLatestRelease("BETA"), fetchLatestRelease("NIGHTLY"),
  ]);
  const releases: ReleaseByChannel = {
    STABLE: stable?.release ?? null,
    BETA: beta?.release ?? null,
    NIGHTLY: nightly?.release ?? null,
  };
  return (
    <div className="wrap">
      <div className="page-head">
        <h1>Download Shadow</h1>
        <p>
          Every release is Ed25519-signed by the control plane and listed with
          its SHA-256 checksum. Verify the APK below before installing —
          fully offline, in your browser.
        </p>
      </div>
      <DownloadHub releases={releases} />
    </div>
  );
}
