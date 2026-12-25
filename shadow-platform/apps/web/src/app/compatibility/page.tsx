import CompatibilityChecker from "@/components/CompatibilityChecker";
import { fetchCatalog } from "@/lib/api";

export const revalidate = 60;
export const metadata = { title: "Shadow Compatibility Checker" };

export default async function CompatibilityPage() {
  const catalog = await fetchCatalog();
  return (
    <div className="wrap">
      <div className="page-head">
        <h1>Check phone compatibility</h1>
        <p>
          Pick your Android version and RAM. Recommendations come from the live
          model catalog — the same signed list the app downloads from.
        </p>
      </div>
      {catalog ? (
        <CompatibilityChecker models={catalog.models} />
      ) : (
        <div className="empty">
          The live catalog is unavailable right now. Shadow itself needs
          Android 7+ and works best with 4 GB RAM or more — try again in a minute.
        </div>
      )}
    </div>
  );
}
