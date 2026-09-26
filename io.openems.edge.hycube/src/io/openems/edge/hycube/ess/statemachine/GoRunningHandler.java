package io.openems.edge.hycube.ess.statemachine;

import java.time.Duration;
import java.time.Instant;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.edge.common.statemachine.StateHandler;
import io.openems.edge.hycube.ess.HycubeEssImpl;
import io.openems.edge.hycube.ess.statemachine.StateMachine.State;

/**
 * Handles the GO_RUNNING state - transition from stopped/undefined to running.
 *
 * <p>
 */
public class GoRunningHandler extends StateHandler<State, Context> {
	@Override
	protected String debugLog() {
		return State.GO_RUNNING.toString();
	}

	private Instant entryAt = Instant.MIN;
	private boolean initializationDone = false;
	private boolean batteryConnected = false;
	
	private static final int WAIT_AFTER_REMOTE_ON = 30;

	@Override
	protected void onEntry(Context context) throws OpenemsNamedException {

		this.entryAt = Instant.now();
		this.initializationDone = false;
		this.batteryConnected = false;
	}


	@Override
	public State runAndGetNextState(Context context) throws OpenemsNamedException {
		final HycubeEssImpl ess = context.getParent();

		// Check for faults before proceeding
		if (ess.hasFaults() || ess.getBattery().hasFaults() ) {
			return State.ERROR;
		}

		if( !initializationDone )
		{
			// end of initialization:switches on the CBi RAU (Remote actuator unit with lockout)
			// - use runtime modbus register list
			// - 
			ess.initializationDone();
			
			initializationDone = true;
		}

		if (Duration.between(this.entryAt, Instant.now()).getSeconds() > WAIT_AFTER_REMOTE_ON )
		{
			return State.RUNNING;
		}

		return State.GO_RUNNING;
	}
}
