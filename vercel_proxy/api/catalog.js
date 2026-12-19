export default async function handler(req, res) {
  const token = process.env.GITHUB_TOKEN;
  const repo = process.env.GITHUB_REPO || "kassousyounes70-bit/StoryLoom";
  const branch = process.env.GITHUB_BRANCH || "main";

  if (!token) {
    return res.status(500).json({ error: "Missing GITHUB_TOKEN environment variable" });
  }

  try {
    const url = `https://api.github.com/repos/${repo}/contents/styles_catalog.json?ref=${encodeURIComponent(branch)}`;
    const ghRes = await fetch(url, {
      headers: {
        Authorization: `Bearer ${token}`,
        Accept: "application/vnd.github.raw+json",
        "User-Agent": "StoryLoom-Vercel-Proxy",
      },
    });

    if (!ghRes.ok) {
      return res.status(ghRes.status).json({ error: `GitHub API error: ${ghRes.status}` });
    }

    const raw = await ghRes.text();
    const catalog = JSON.parse(raw);

    // Attach ready-to-use Vercel proxy URLs for each style
    const proto = req.headers["x-forwarded-proto"] || "https";
    const host = req.headers.host;
    const base = `${proto}://${host}`;

    if (Array.isArray(catalog.styles)) {
      catalog.styles = catalog.styles
        .filter((s) => s.enabled !== false)
        .map((s) => ({
          ...s,
          download_url: `${base}/api/style?id=${encodeURIComponent(s.id)}`,
          preview_url: `${base}/api/preview?id=${encodeURIComponent(s.id)}`,
        }));
    }

    res.setHeader("Cache-Control", "s-maxage=120, stale-while-revalidate=300");
    return res.status(200).json(catalog);
  } catch (err) {
    return res.status(500).json({ error: String(err?.message || err) });
  }
}
