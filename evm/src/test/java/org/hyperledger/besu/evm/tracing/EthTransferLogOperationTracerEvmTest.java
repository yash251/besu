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
package org.hyperledger.besu.evm.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import org.hyperledger.besu.datatypes.Address;
import org.hyperledger.besu.datatypes.Hash;
import org.hyperledger.besu.datatypes.Log;
import org.hyperledger.besu.datatypes.LogTopic;
import org.hyperledger.besu.datatypes.Wei;
import org.hyperledger.besu.evm.Code;
import org.hyperledger.besu.evm.EVM;
import org.hyperledger.besu.evm.MainnetEVMs;
import org.hyperledger.besu.evm.frame.BlockValues;
import org.hyperledger.besu.evm.frame.ExceptionalHaltReason;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.hyperledger.besu.evm.internal.EvmConfiguration;
import org.hyperledger.besu.evm.precompile.PrecompileContractRegistry;
import org.hyperledger.besu.evm.processor.MessageCallProcessor;
import org.hyperledger.besu.evm.testutils.TestEvmConfigurations;
import org.hyperledger.besu.evm.toy.ToyWorld;
import org.hyperledger.besu.evm.worldstate.WorldUpdater;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

import org.apache.tuweni.bytes.Bytes;
import org.apache.tuweni.bytes.Bytes32;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Runs {@link EthTransferLogOperationTracer} in the EVM loop, on both interpreters. */
class EthTransferLogOperationTracerEvmTest {

  private static final Address SENDER = Address.fromHexString("0x5e4d");
  private static final Address CONTRACT = Address.fromHexString("0xc0de");
  private static final Address BENEFICIARY = Address.fromHexString("0xbe4e");
  private static final Wei CONTRACT_BALANCE = Wei.of(1000);

  // SELFDESTRUCT
  private static final Bytes SELFDESTRUCT_ON_EMPTY_STACK = Bytes.fromHexString("0xff");
  // PUSH20 BENEFICIARY SELFDESTRUCT
  private static final Bytes SELFDESTRUCT_TO_BENEFICIARY =
      Bytes.concatenate(Bytes.of(0x73), BENEFICIARY.getBytes(), Bytes.of(0xff));

  record Outcome(MessageFrame.State state, Optional<ExceptionalHaltReason> haltReason, long gas) {}

  static Stream<Arguments> evms() {
    final List<Arguments> evms = new ArrayList<>();
    final List<Function<EvmConfiguration, EVM>> forks =
        List.of(
            MainnetEVMs::paris,
            MainnetEVMs::shanghai,
            MainnetEVMs::cancun,
            MainnetEVMs::prague,
            c -> MainnetEVMs.osaka(BigInteger.ONE, c));
    final List<String> names = List.of("paris", "shanghai", "cancun", "prague", "osaka");
    for (int i = 0; i < forks.size(); i++) {
      evms.add(
          Arguments.of(names.get(i) + " v1", forks.get(i).apply(TestEvmConfigurations.EVM_V1)));
      evms.add(
          Arguments.of(names.get(i) + " v2", forks.get(i).apply(TestEvmConfigurations.EVM_V2)));
    }
    return evms.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("evms")
  void selfDestructOnEmptyStackHaltsAsWithoutTracer(final String name, final EVM evm) {
    final EthTransferLogOperationTracer tracer = new EthTransferLogOperationTracer();

    final Outcome untraced =
        run(evm, SELFDESTRUCT_ON_EMPTY_STACK, 100_000, false, OperationTracer.NO_TRACING);
    final Outcome traced = run(evm, SELFDESTRUCT_ON_EMPTY_STACK, 100_000, false, tracer);

    assertThat(untraced.haltReason()).contains(ExceptionalHaltReason.INSUFFICIENT_STACK_ITEMS);
    assertThat(traced).isEqualTo(untraced);
    assertThat(tracer.getLogs()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("evms")
  void selfDestructOnEmptyStackInStaticFrameHaltsAsWithoutTracer(final String name, final EVM evm) {
    final EthTransferLogOperationTracer tracer = new EthTransferLogOperationTracer();

    final Outcome untraced =
        run(evm, SELFDESTRUCT_ON_EMPTY_STACK, 100_000, true, OperationTracer.NO_TRACING);
    final Outcome traced = run(evm, SELFDESTRUCT_ON_EMPTY_STACK, 100_000, true, tracer);

    assertThat(untraced.haltReason()).isPresent();
    assertThat(traced).isEqualTo(untraced);
    assertThat(tracer.getLogs()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("evms")
  void completedSelfDestructIsLogged(final String name, final EVM evm) {
    final EthTransferLogOperationTracer tracer = new EthTransferLogOperationTracer();

    final Outcome traced = run(evm, SELFDESTRUCT_TO_BENEFICIARY, 100_000, false, tracer);

    assertThat(traced.state()).isEqualTo(MessageFrame.State.COMPLETED_SUCCESS);
    assertThat(tracer.getLogs())
        .containsExactly(
            new Log(
                EthTransferLogOperationTracer.SIMULATION_TRANSFER_ADDRESS,
                CONTRACT_BALANCE,
                List.of(
                    LogTopic.create(EthTransferLogOperationTracer.SIMULATION_TRANSFER_TOPIC),
                    LogTopic.create(Bytes32.leftPad(CONTRACT.getBytes())),
                    LogTopic.create(Bytes32.leftPad(BENEFICIARY.getBytes())))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("evms")
  void selfDestructThatRunsOutOfGasIsNotLogged(final String name, final EVM evm) {
    final EthTransferLogOperationTracer tracer = new EthTransferLogOperationTracer();

    // enough for PUSH20, not for SELFDESTRUCT
    final Outcome untraced =
        run(evm, SELFDESTRUCT_TO_BENEFICIARY, 1_000, false, OperationTracer.NO_TRACING);
    final Outcome traced = run(evm, SELFDESTRUCT_TO_BENEFICIARY, 1_000, false, tracer);

    assertThat(untraced.haltReason()).contains(ExceptionalHaltReason.INSUFFICIENT_GAS);
    assertThat(traced).isEqualTo(untraced);
    assertThat(tracer.getLogs()).isEmpty();
  }

  private static Outcome run(
      final EVM evm,
      final Bytes code,
      final long gas,
      final boolean isStatic,
      final OperationTracer tracer) {
    final ToyWorld world = new ToyWorld();
    final WorldUpdater setup = world.updater();
    setup.getOrCreate(SENDER).setBalance(Wei.of(1_000_000));
    setup.getOrCreate(CONTRACT).setBalance(CONTRACT_BALANCE);
    setup.commit();
    final MessageFrame frame =
        MessageFrame.builder()
            .enableEvmV2(evm.getEvmConfiguration().enableEvmV2())
            .type(MessageFrame.Type.MESSAGE_CALL)
            .worldUpdater(world.updater())
            .initialGas(gas)
            .address(CONTRACT)
            .originator(SENDER)
            .gasPrice(Wei.ONE)
            .blobGasPrice(Wei.ONE)
            .inputData(Bytes.EMPTY)
            .sender(SENDER)
            .value(Wei.ZERO)
            .apparentValue(Wei.ZERO)
            .contract(CONTRACT)
            .code(new Code(code))
            .blockValues(new BlockValues() {})
            .completer(__ -> {})
            .miningBeneficiary(Address.ZERO)
            .blockHashLookup((__, ___) -> Hash.ZERO)
            .isStatic(isStatic)
            .build();
    final MessageCallProcessor processor =
        new MessageCallProcessor(evm, new PrecompileContractRegistry());
    while (!frame.getMessageFrameStack().isEmpty()) {
      processor.process(frame.getMessageFrameStack().peekFirst(), tracer);
    }
    return new Outcome(frame.getState(), frame.getExceptionalHaltReason(), frame.getRemainingGas());
  }
}
