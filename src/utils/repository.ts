import type { PendingRepository } from "../api/types";

export interface RepositoryDraft {
  name: string;
  indexUrl: string;
  publicKey: string;
}

export function repositoryReview(repo: Pick<PendingRepository, "id" | "name" | "verified" | "fingerprint">) {
  return {
    name: repo.name?.trim() || repo.id,
    verified: repo.verified === true && !!repo.fingerprint?.trim(),
  };
}
