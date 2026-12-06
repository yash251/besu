/*
 * Copyright contributors to Besu.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.hyperledger.besu.ethereum.api.jsonrpc.internal.methods;

import org.hyperledger.besu.ethereum.api.jsonrpc.internal.JsonRpcRequestContext;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.exception.InvalidJsonRpcParameters;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.exception.RejectedParametersException;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.parameters.BlockParameter;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.parameters.BlockParameterOrBlockHash;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.parameters.JsonRpcParameter.JsonRpcParameterException;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.response.JsonRpcError;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.response.JsonRpcErrorResponse;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.response.JsonRpcResponse;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.response.JsonRpcSuccessResponse;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.response.RpcErrorType;
import org.hyperledger.besu.ethereum.api.query.BlockchainQueries;
import org.hyperledger.besu.ethereum.core.BlockHeader;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.common.base.Suppliers;

public abstract class AbstractBlockParameterMethod implements JsonRpcMethod {

  protected final Supplier<BlockchainQueries> blockchainQueriesSupplier;

  protected AbstractBlockParameterMethod(final BlockchainQueries blockchainQueries) {
    this(Suppliers.ofInstance(blockchainQueries));
  }

  protected AbstractBlockParameterMethod(
      final Supplier<BlockchainQueries> blockchainQueriesSupplier) {
    this.blockchainQueriesSupplier = blockchainQueriesSupplier;
  }

  protected abstract BlockParameter blockParameter(JsonRpcRequestContext request);

  protected abstract Object resultByBlockNumber(JsonRpcRequestContext request, long blockNumber);

  /**
   * Reads an optional EIP-1898 block parameter that is not a block hash: a tag, a number, or a
   * {@code {"blockNumber": ...}} object. Methods that also accept a {@code {"blockHash": ...}}
   * object resolve it before they call this.
   *
   * @param request the JSON-RPC request
   * @param index the index of the block parameter
   * @param defaultValue the block parameter to use when the parameter is absent
   * @return the block parameter
   * @throws InvalidJsonRpcParameters if the parameter is not a valid block parameter
   */
  protected static BlockParameter eip1898BlockParameter(
      final JsonRpcRequestContext request, final int index, final BlockParameter defaultValue) {
    try {
      return request.getOptionalParameter(index, BlockParameter.class).orElse(defaultValue);
    } catch (final JsonRpcParameterException e) {
      // BlockParameter only reads strings, so read the {"blockNumber": ...} object here
      final OptionalLong blockNumber = blockNumberObject(request, index);
      if (blockNumber.isPresent()) {
        return new BlockParameter(blockNumber.getAsLong());
      }
      throw new InvalidJsonRpcParameters(
          "Invalid block parameter (index " + index + ")", RpcErrorType.INVALID_BLOCK_PARAMS, e);
    }
  }

  private static OptionalLong blockNumberObject(
      final JsonRpcRequestContext request, final int index) {
    try {
      return request
          .getOptionalParameter(index, BlockParameterOrBlockHash.class)
          .filter(blockParameter -> blockParameter.getHash().isEmpty())
          .map(BlockParameterOrBlockHash::getNumber)
          .orElse(OptionalLong.empty());
    } catch (final JsonRpcParameterException e) {
      return OptionalLong.empty();
    }
  }

  protected BlockchainQueries getBlockchainQueries() {
    return blockchainQueriesSupplier.get();
  }

  protected Object pendingResult(final JsonRpcRequestContext request) {
    // TODO: Update once we mine and better understand pending semantics.
    // For now act like we are not mining and just return latest.
    return latestResult(request);
  }

  protected Object latestResult(final JsonRpcRequestContext request) {
    return resultByBlockNumber(request, blockchainQueriesSupplier.get().headBlockNumber());
  }

  protected Object finalizedResult(final JsonRpcRequestContext request) {
    return posRelatedResult(request, BlockchainQueries::finalizedBlockHeader);
  }

  protected Object safeResult(final JsonRpcRequestContext request) {
    return posRelatedResult(request, BlockchainQueries::safeBlockHeader);
  }

  /**
   * Returns the result when the safe or finalized tag does not resolve to a block. Methods whose
   * result for an unknown block is null override this to return null.
   *
   * @param request the JSON-RPC request
   * @return the result for an unresolved safe or finalized tag
   */
  protected Object unresolvedTagResult(final JsonRpcRequestContext request) {
    return new JsonRpcErrorResponse(request.getRequest().getId(), RpcErrorType.UNKNOWN_BLOCK);
  }

  private Object posRelatedResult(
      final JsonRpcRequestContext request,
      final Function<BlockchainQueries, Optional<BlockHeader>> blockHeaderSupplier) {

    return blockHeaderSupplier
        .apply(blockchainQueriesSupplier.get())
        .map(header -> resultByBlockNumber(request, header.getNumber()))
        .orElseGet(() -> unresolvedTagResult(request));
  }

  protected Object findResultByParamType(final JsonRpcRequestContext request) {
    final BlockParameter blockParam = blockParameter(request);
    final Optional<Long> blockNumber = blockParam.getNumber();

    if (blockNumber.isPresent()) {
      return resultByBlockNumber(request, blockNumber.get());
    } else if (blockParam.isLatest()) {
      return latestResult(request);
    } else if (blockParam.isFinalized()) {
      return finalizedResult(request);
    } else if (blockParam.isSafe()) {
      return safeResult(request);
    } else {
      return pendingResult(request);
    }
  }

  @Override
  public JsonRpcResponse response(final JsonRpcRequestContext requestContext) {
    final Object response;
    try {
      response = findResultByParamType(requestContext);
    } catch (final RejectedParametersException e) {
      return new JsonRpcErrorResponse(
          requestContext.getRequest().getId(),
          new JsonRpcError(e.getRpcErrorType().getCode(), e.getMessage(), null));
    }

    if (response instanceof JsonRpcErrorResponse jsonRpcErrorResponse) {
      return new JsonRpcErrorResponse(
          requestContext.getRequest().getId(), jsonRpcErrorResponse.getError());
    }

    return new JsonRpcSuccessResponse(requestContext.getRequest().getId(), response);
  }
}
