import { CreateModelSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { deleteHandler, updateHandler } from "@/lib/admin-crud";
export const dynamic = "force-dynamic";
export const PUT = updateHandler(db.modelCatalogItem, "models:write", "ModelCatalogItem", CreateModelSchema.partial());
export const DELETE = deleteHandler(db.modelCatalogItem, "models:write", "ModelCatalogItem");
