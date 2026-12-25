import ModelDirectory from "@/components/ModelDirectory";
import { fetchCatalog, fetchStatus } from "@/lib/api";

export const revalidate = 60;
export const metadata = { title: "Shadow Models — GGUF & Vosk Directory" };

export default async function ModelsPage() {
  const [catalog, status] = await Promise.all([fetchCatalog(), fetchStatus()]);
  return (
    <div className="wrap">
      <div className="page-head">
        <h1>Model directory</h1>
        <p>
          Live GGUF language models and Vosk voice packs from the signed
          catalog. Every file lists its SHA-256 — verify before use.
        </p>
      </div>
      {catalog ? (
        <ModelDirectory models={catalog.models} mirrors={status?.mirrors ?? []} />
      ) : (
        <div className="empty">
          The live catalog is unavailable right now. Models already downloaded
          in the app keep working fully offline.
        </div>
      )}
    </div>
  );
}
