package io.openems.edge.evcs.heidelberg.energy;

import static io.openems.edge.bridge.modbus.api.ElementToChannelConverters.SCALE_FACTOR_2;
import static io.openems.edge.bridge.modbus.api.ElementToChannelConverters.SCALE_FACTOR_3;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.component.annotations.ReferencePolicyOption;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventHandler;
import org.osgi.service.event.propertytypes.EventTopics;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.common.exceptions.OpenemsError;
import io.openems.common.exceptions.OpenemsException;
import io.openems.common.types.MeterType;
import io.openems.common.utils.FunctionUtils;
import io.openems.edge.bridge.modbus.api.AbstractOpenemsModbusComponent;
import io.openems.edge.bridge.modbus.api.BridgeModbus;
import io.openems.edge.bridge.modbus.api.ModbusComponent;
import io.openems.edge.bridge.modbus.api.ModbusProtocol;
import io.openems.edge.bridge.modbus.api.element.SignedWordElement;
import io.openems.edge.bridge.modbus.api.element.UnsignedDoublewordElement;
import io.openems.edge.bridge.modbus.api.element.UnsignedWordElement;
import io.openems.edge.bridge.modbus.api.element.WordOrder;
import io.openems.edge.bridge.modbus.api.task.FC4ReadInputRegistersTask;
import io.openems.edge.bridge.modbus.api.task.FC6WriteRegisterTask;
import io.openems.edge.common.channel.IntegerReadChannel;
import io.openems.edge.common.channel.IntegerWriteChannel;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.event.EdgeEventConstants;
import io.openems.edge.common.sum.GridMode;
import io.openems.edge.common.taskmanager.Priority;
import io.openems.edge.evcs.api.CalculateEnergySession;
import io.openems.edge.evcs.api.ChargeStateHandler;
import io.openems.edge.evcs.api.Evcs;
import io.openems.edge.evcs.api.EvcsPower;
import io.openems.edge.evcs.api.EvcsUtils;
import io.openems.edge.evcs.api.ManagedEvcs;
import io.openems.edge.evcs.api.Phases;
import io.openems.edge.evcs.api.Status;
import io.openems.edge.evcs.api.WriteHandler;
import io.openems.edge.meter.api.ElectricityMeter;
import io.openems.edge.meter.api.PhaseRotation;
import io.openems.edge.timedata.api.Timedata;
import io.openems.edge.timedata.api.TimedataProvider;

@Designate(ocd = Config.class, factory = true)
@Component(//
		name = "Evcs.Heidelberg.Energy.Control", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
@EventTopics({ //
		EdgeEventConstants.TOPIC_CYCLE_AFTER_PROCESS_IMAGE, //
		EdgeEventConstants.TOPIC_CYCLE_EXECUTE_WRITE //
})
public class EvcsHeidelbergEnergyImpl extends AbstractOpenemsModbusComponent implements EvcsHeidelbergEnergy, ManagedEvcs,
		Evcs, ElectricityMeter, ModbusComponent, EventHandler, TimedataProvider, OpenemsComponent {

	private final CalculateEnergySession calculateEnergySession = new CalculateEnergySession(this);
	private Config config;
	private StatusConverter statusConverter = new StatusConverter(this);

	private final Logger log = LoggerFactory.getLogger(EvcsHeidelbergEnergyImpl.class);

	private static final int WATCHDOG_DISABLE = 0;
	private static final int STANDBY_DISABLE = 4;
	// The Heidelberg Evcs has a scale factor of 10 for Current (i.e. 160 = 16A)
	private static final int FAILSAFE_CURRENT = 60;

	@Reference(policy = ReferencePolicy.DYNAMIC, policyOption = ReferencePolicyOption.GREEDY, cardinality = ReferenceCardinality.OPTIONAL)
	private volatile Timedata timedata = null;

	@Reference
	protected ConfigurationAdmin cm;

	@Reference
	private EvcsPower evcsPower;

	private final ChargeStateHandler chargeStateHandler = new ChargeStateHandler(this);

	private final WriteHandler writeHandler = new WriteHandler(this);

	private Phases phases = Phases.THREE_PHASE;
	
	@Reference
	protected ComponentManager componentManager;

	
	@Override
	@Reference(policy = ReferencePolicy.STATIC, policyOption = ReferencePolicyOption.GREEDY, cardinality = ReferenceCardinality.MANDATORY)
	protected void setModbus(BridgeModbus modbus) {
		super.setModbus(modbus);
	}

	public EvcsHeidelbergEnergyImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				ModbusComponent.ChannelId.values(), //
				ManagedEvcs.ChannelId.values(), //
				ElectricityMeter.ChannelId.values(), //
				Evcs.ChannelId.values(), //
				EvcsHeidelbergEnergy.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, Config config) throws OpenemsException {
		this.config = config;
		if (super.activate(context, config.id(), config.alias(), config.enabled(), config.modbusUnitId(), this.cm,
				"Modbus", config.modbus_id())) {
			return;
		}
		this.installStateListener();
		
		_setPhases( phases );

		int min = EvcsUtils.milliampereToWatt(this.config.minHwCurrent(), phases.getValue() );
		int max = EvcsUtils.milliampereToWatt(this.config.maxHwCurrent(), phases.getValue() );

		this._setFixedMinimumHardwarePower( min );
		this._setFixedMaximumHardwarePower( max );
		
		this.getMinimumHardwarePowerChannel().setNextValue(min);
		this.getMaximumHardwarePowerChannel().setNextValue(max);

//		calculatePhasePower( ElectricityMeter.ChannelId.CURRENT_L1, ElectricityMeter.ChannelId.VOLTAGE_L1, ElectricityMeter.ChannelId.ACTIVE_POWER_L1 );
//		calculatePhasePower( ElectricityMeter.ChannelId.CURRENT_L2, ElectricityMeter.ChannelId.VOLTAGE_L2, ElectricityMeter.ChannelId.ACTIVE_POWER_L2 );
//		calculatePhasePower( ElectricityMeter.ChannelId.CURRENT_L3, ElectricityMeter.ChannelId.VOLTAGE_L3, ElectricityMeter.ChannelId.ACTIVE_POWER_L3 );

		_setPowerPrecision( 1.0 );
	}

	private void calculatePhasePower( io.openems.edge.common.channel.ChannelId currentChannelId, io.openems.edge.common.channel.ChannelId voltageChannelId, 
			io.openems.edge.common.channel.ChannelId powerChannelId )
	{
		IntegerReadChannel voltageChannel = channel( voltageChannelId );
		IntegerReadChannel currentChannel = channel( currentChannelId );
		IntegerWriteChannel powerChannel = channel( powerChannelId );
		
		voltageChannel.onChange( ( oldValue, newValue ) -> 
		{
			int voltage = newValue.get();
			
			int current = currentChannel.value().orElse(0);
			
			int power = voltage * current;
			
			powerChannel.setNextValue( power );
		} );

		currentChannel.onChange( ( oldValue, newValue ) -> 
		{
			int current = newValue.get();
			
			int voltage = voltageChannel.value().orElse(0);
			
			int power = voltage * current;
			
			powerChannel.setNextValue( power );
		} );
	}
	
	@Override
	@Deactivate
	protected void deactivate() {
		super.deactivate();
	}

	@Override
	public PhaseRotation getPhaseRotation() {
		return this.config.phaseRotation();
	}

	@Override
	public void handleEvent(Event event) {
		if (!this.isEnabled()) {
			return;
		}
		switch (event.getTopic()) {
		case EdgeEventConstants.TOPIC_CYCLE_EXECUTE_WRITE ->
			this.writeHandler.run();
		case EdgeEventConstants.TOPIC_CYCLE_AFTER_PROCESS_IMAGE -> {
			this.calculateEnergySession.update(this.statusConverter.isVehicleConnected());
			this.updateErrorChannel();
			this.applyEvcsConfiguration();
		}
		}
	}

	private void installStateListener() {
		this.channel(EvcsHeidelbergEnergy.ChannelId.HEIDELBERG_STATE).onUpdate((value) -> {
			this.statusConverter.applyHeidelbergStatus(value);
		});
	}

	private void updateErrorChannel() {
		this._setChargingstationCommunicationFailed(this.getModbusCommunicationFailed());

		// we want to report charging station errors to the customer
		this._setError(this.getStatus() == Status.ERROR);
	}

	/*
	 * The Heidelberg Energy Evcs has a 'Watchdog' and 'Standby' functionality that
	 * will disable the Modbus communication if the values are not set from an
	 * external Modbus source (i.e OpenEms). This Method will also set the necessary
	 * Maximum allowed Current and Failsafe Current that will otherwise be
	 * initialized as 0 in the Evcs Hardware.
	 */
	private void applyEvcsConfiguration() {
		try {
			this.setWatchdog(WATCHDOG_DISABLE);
			/*
			 * The Heidelberg Energy will change to Standby mode if no car is connected and
			 * will disable Modbus communication The value 4 needs to be set to disable the
			 * Standby functionality
			 */
			this.setStandby(STANDBY_DISABLE);
			/*
			 * The Heidelberg will initialize the Maximum current and the Failsafe Current
			 * with 0 when Modbus communication is established. Everything below 60 (=6A) is
			 * interpreted as 0A. 160 (=16A) is the maximum.
			 */
		} catch (OpenemsError.OpenemsNamedException e) {
			FunctionUtils.doNothing();
		}
	}

	@Override
	protected ModbusProtocol defineModbusProtocol() {
		final var phaseRotated = this.getPhaseRotation();
		// Some Evcs can have an offset of 30001 so it might be necessary to
		// differentiate in the future
		int offset = 0;
		return new ModbusProtocol(this, //
				new FC4ReadInputRegistersTask(offset + 5, Priority.HIGH, //
						m(EvcsHeidelbergEnergy.ChannelId.HEIDELBERG_STATE, new UnsignedWordElement(offset + 5)), //
						m(phaseRotated.channelCurrentL1(), new UnsignedWordElement(offset + 6), SCALE_FACTOR_2), //
						m(phaseRotated.channelCurrentL2(), new UnsignedWordElement(offset + 7), SCALE_FACTOR_2), //
						m(phaseRotated.channelCurrentL3(), new UnsignedWordElement(offset + 8), SCALE_FACTOR_2), //
						m(EvcsHeidelbergEnergy.ChannelId.TEMPERATURE_PCB, new UnsignedWordElement(offset + 9)), //
						m(phaseRotated.channelVoltageL1(), new UnsignedWordElement(offset + 10), SCALE_FACTOR_3), //
						m(phaseRotated.channelVoltageL2(), new UnsignedWordElement(offset + 11), SCALE_FACTOR_3), //
						m(phaseRotated.channelVoltageL3(), new UnsignedWordElement(offset + 12), SCALE_FACTOR_3), //
						m(EvcsHeidelbergEnergy.ChannelId.EXTERNAL_LOCK_STATE, new UnsignedWordElement(offset + 13)), //
						m(ElectricityMeter.ChannelId.ACTIVE_POWER, new UnsignedWordElement(offset + 14)),
						m(EvcsHeidelbergEnergy.ChannelId.ENERGY_SINCE_POWER_ON, new UnsignedDoublewordElement(offset + 15).wordOrder(WordOrder.MSWLSW)),
						m(ElectricityMeter.ChannelId.ACTIVE_PRODUCTION_ENERGY, new UnsignedDoublewordElement(offset + 17).wordOrder(WordOrder.MSWLSW))
						
						), //
				new FC6WriteRegisterTask(offset + 257, //
						m(EvcsHeidelbergEnergy.ChannelId.WATCHDOG_TIME, new SignedWordElement(offset + 257))), //
				new FC6WriteRegisterTask(offset + 258, //
						m(EvcsHeidelbergEnergy.ChannelId.STANDBY, new SignedWordElement(offset + 258))), //
				new FC6WriteRegisterTask(offset + 261, //
						m(EvcsHeidelbergEnergy.ChannelId.MAX_CURRENT, new SignedWordElement(offset + 261))), //
				new FC6WriteRegisterTask(offset + 262, //
						m(EvcsHeidelbergEnergy.ChannelId.FAILSAFE_CURRENT, new SignedWordElement(offset + 262))));

	}

	@Override
	public MeterType getMeterType() {
		if (this.config.readOnly()) {
			return MeterType.CONSUMPTION_METERED;
		} else {
			return MeterType.MANAGED_CONSUMPTION_METERED;
		}
	}

	@Override
	public Timedata getTimedata() {
		return this.timedata;
	}

	@Override
	public EvcsPower getEvcsPower() {
		return this.evcsPower;
	}

	@Override
	public int getConfiguredMinimumHardwarePower() {
		
		return EvcsUtils.milliampereToWatt(this.config.minHwCurrent(), phases.getValue() );
	}

	@Override
	public int getConfiguredMaximumHardwarePower() {
		return EvcsUtils.milliampereToWatt(this.config.maxHwCurrent(), phases.getValue() );
	}

	@Override
	public boolean getConfiguredDebugMode() {
		return this.config.debugMode();
	}

	@Override
	public boolean applyChargePowerLimit(int power) throws Exception {
		
		int milliAmp = EvcsUtils.wattToMilliampere( power, phases.getValue() );
		
		int deziAmp = milliAmp/100;
		
		int failSaveCurrent = FAILSAFE_CURRENT;
		
		if( deziAmp < 60 )
		{
			deziAmp = 0;
			failSaveCurrent = 0;
		}
		
		setMaxCurrent(deziAmp);
		this.getMaxCurrentChannel().setNextValue(deziAmp);
		
		setFailsafeCurrent(failSaveCurrent);

		return true;
	}

	@Override
	public boolean pauseChargeProcess() throws Exception {
		applyChargePowerLimit( 0 );
		return true;
	}

	@Override
	public boolean applyDisplayText(String text) throws OpenemsException {
		return false;
	}

	@Override
	public int getMinimumTimeTillChargingLimitTaken() {
		return 30;
	}

	@Override
	public ChargeStateHandler getChargeStateHandler() {
		return this.chargeStateHandler;
	}

	@Override
	public void logDebug(String message) {
		if (this.config.debugMode()) {
			this.logInfo(this.log, message);
		}
	}

}