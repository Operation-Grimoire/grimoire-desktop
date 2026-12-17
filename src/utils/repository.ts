import type { PendingRepository } from "../api/types";

export interface RepositoryDraft {
  name: string;
  indexUrl: string;
  publicKey: string;
}

export function repositoryReview(repo: Pick<PendingRepository, "id" | "indexUrl" | "name" | "verified" | "fingerprint">) {
  const verified = repo.verified === true && !!repo.fingerprint?.trim();
  return {
    name: repo.name?.trim() || repo.id,
    verified,
    plaintext: !verified && repo.indexUrl.toLowerCase().startsWith("http://"),
  };
}
