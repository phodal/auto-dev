import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

function required(name) {
  const value = sdk[name];
  if (value == null) throw new Error(`Kotlin export ${name} is missing`);
  return value;
}

function constant(name) {
  const value = required(name);
  return typeof value.get === "function" ? value.get() : value;
}

export const VIRTUAL_MODEL_API = constant("jsVirtualModelApi");
export const VIRTUAL_MODEL_STATE_ENTRY = constant("jsVirtualModelStateEntry");

export const isVirtualModel = required("jsIsVirtualModel");
export const getBranchSelection = required("jsGetBranchSelection");
export const findLatestResponse = required("jsFindLatestResponse");
export const getVirtualModelState = required("jsGetVirtualModelState");
export const createVirtualModel = required("jsCreateVirtualModel");
