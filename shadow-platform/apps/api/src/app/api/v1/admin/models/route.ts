import { CreateModelSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { createHandler, listHandler } from "@/lib/admin-crud";
export const dynamic = "force-dynamic";
export const GET = listHandler(db.modelCatalogItem, "models:read");
export const POST = createHandler(db.modelCatalogItem, "models:write", "ModelCatalogItem", CreateModelSchema);
