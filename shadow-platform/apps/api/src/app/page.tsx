export default function Page() {
  return (
    <main style={{ background: "#09090B", color: "#FAFAFA", minHeight: "100vh",
      display: "grid", placeItems: "center", fontFamily: "system-ui" }}>
      <div>
        <h1>Shadow Control Plane API</h1>
        <p style={{ color: "#8E8E93" }}>Signed sync API at /api/v1/public — health at /api/healthz</p>
      </div>
    </main>
  );
}
