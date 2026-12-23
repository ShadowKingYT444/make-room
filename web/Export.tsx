import { useState } from "react";
import {
  CheckCircle2,
  Download,
  FolderDown,
  LoaderCircle,
  HardDriveDownload,
} from "lucide-react";
import {
  base,
  media,
  request,
  count,
  fmt,
  type Job,
  type Config,
  type Plan,
} from "./lib";
export default function Export({
  job,
  config,
  plan,
  skipped,
}: {
  job: Job;
  config: Config;
  plan: Plan;
  skipped: number;
}) {
  const [busy, setBusy] = useState(""),
    [folder, setFolder] = useState(""),
    [error, setError] = useState("");
  const [backup, setBackup] = useState("");
  async function protect() {
    setBusy("backup");
    setError("");
    try {
      const result = await request<{
        folder: string;
        verified: boolean;
        count: number;
      }>(base(job) + "/backup", {});
      if (!result.verified || result.count !== job.items.length)
        throw new Error("Could not verify all files. Keep the originals.");
      setBackup(result.folder);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy("");
    }
  }
  async function save(zip: boolean) {
    setBusy(zip ? "zip" : "folder");
    setError("");
    try {
      if (zip) {
        const { key } = await request<{ key: string }>(
          base(job) + "/export",
          config,
        );
        const a = document.createElement("a");
        a.href = media(job, key);
        a.download = "Make Room.zip";
        document.body.append(a);
        a.click();
        a.remove();
      } else {
        const result = await request<{ folder: string }>(
          base(job) + "/save",
          config,
        );
        setFolder(result.folder);
      }
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy("");
    }
  }
  return (
    <>
      <p>
        {count(plan.entries.length, "file")} · {fmt(plan.output, 2)} of video ·{" "}
        {plan.saved >= 0
          ? fmt(plan.saved, 2) + " smaller"
          : fmt(-plan.saved, 2) + " larger"}
      </p>
      {skipped > 0 && (
        <p className="warning">
          This export leaves out {count(skipped, "unmatched moment")}.
        </p>
      )}
      <div className="filelist">
        {plan.entries.map((entry) => (
          <a
            href={
              media(job, entry.key) +
              "?download=" +
              encodeURIComponent(entry.name)
            }
            download={entry.name}
            key={entry.name}
            title={"Download " + entry.name}
          >
            <div>
              <b>{entry.name}</b>
              <small>
                {
                  {
                    rescue: "Rescued moment",
                    smaller: "Optimized",
                    original: "Original",
                  }[entry.type]
                }{" "}
                · {fmt(entry.size, 2)}
              </small>
            </div>
            <Download size={17} />
          </a>
        ))}
      </div>
      <p>
        Check the exported files and back up your originals. Space is freed only
        when you move or replace the originals yourself.
      </p>
      {error && (
        <p role="alert" className="warning">
          {error}
        </p>
      )}
      {folder ? (
        <div className="success">
          <CheckCircle2 />{" "}
          <div>
            Saved on the computer<b>{folder}</b>
          </div>
        </div>
      ) : (
        <button
          className="primary wide"
          disabled={!!busy}
          onClick={() => save(false)}
        >
          {busy === "folder" ? (
            <LoaderCircle className="spin" />
          ) : (
            <FolderDown />
          )}
          Save to computer
        </button>
      )}
      <button
        className="secondary wide"
        disabled={!!busy}
        onClick={() => save(true)}
      >
        {busy === "zip" ? <LoaderCircle className="spin" /> : <Download />}
        Download ZIP to this device
      </button>
      <div className="backup">
        {backup ? (
          <div className="success">
            <CheckCircle2 />
            <div>
              All {count(job.items.length, "original")} verified on the computer
              <b>{backup}</b>
            </div>
          </div>
        ) : (
          <>
            <button className="link" disabled={!!busy} onClick={protect}>
              {busy === "backup" ? (
                <LoaderCircle className="spin" />
              ) : (
                <HardDriveDownload />
              )}
              Back up all originals to computer · {fmt(plan.total, 2)}
            </button>
            <p>
              Includes excluded videos. Each copy is checked against the
              imported file.
            </p>
          </>
        )}
      </div>
    </>
  );
}
