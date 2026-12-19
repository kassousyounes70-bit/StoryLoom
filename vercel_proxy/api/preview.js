export default async function handler(req, res) {
  const token = process.env.GITHUB_TOKEN;
  const repo = process.env.GITHUB_REPO || "kassousyounes70-bit/StoryLoom";
  const branch = process.env.GITHUB_BRANCH || "main";
  const id = String(req.query.id || "").trim();

  if (!token) return res.status(500).json({ error: "Missing GITHUB_TOKEN" });
  if (!id || !/^[a-zA-Z0-9_-]+$/.test(id)) return res.status(400).json({ error: "Invalid style id" });

  try {
    const headers = {
      Authorization: `Bearer ${token}`,
      Accept: "application/vnd.github.raw+json",
      "User-Agent": "StoryLoom-Vercel-Proxy",
    };

    const catRes = await fetch(`https://api.github.com/repos/${repo}/contents/styles_catalog.json?ref=${encodeURIComponent(branch)}`, { headers });
    if (!catRes.ok) return res.status(catRes.status).json({ error: "Failed to read catalog" });
    const catalog = JSON.parse(await catRes.text());
    const entry = (catalog.styles || []).find((s) => s.id === id && s.enabled !== false);
    if (!entry || !entry.preview_video) return res.status(404).json({ error: "Preview not found" });

    const relPath = String(entry.preview_video).replace(/^\/+/, "");
    if (relPath.includes("..") || !relPath.startsWith("previews/")) {
      return res.status(400).json({ error: "Invalid preview path" });
    }

    const fileRes = await fetch(`https://api.github.com/repos/${repo}/contents/${relPath}?ref=${encodeURIComponent(branch)}`, { headers });
    if (!fileRes.ok) return res.status(fileRes.status).json({ error: "Preview video not found in repo" });

    const buf = Buffer.from(await fileRes.arrayBuffer());
    res.setHeader("Content-Type", "video/mp4");
    res.setHeader("Cache-Control", "s-maxage=600, stale-while-revalidate=3600");
    return res.status(200).send(buf);
  } catch (err) {
    return res.status(500).json({ error: String(err?.message || err) });
  }
}
